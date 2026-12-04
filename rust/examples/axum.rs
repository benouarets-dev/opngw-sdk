//! An axum application on opngw: routes that use the bindings, and opngw's invocations (cron
//! fires, a queue consumer and a durable workflow) answered by the `tower` layer.
//!
//! ```sh
//! OPNGW_BINDINGS_URL=http://127.0.0.1:7787 OPNGW_INVOCATION_TOKEN=dev \
//!   cargo run --example axum --features tower
//! ```

use std::time::Duration;

use axum::Router;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use opngw::queue::MessageBatch;
use opngw::workflows::{Step, StepConfig, Workflow, WorkflowEvent};
use opngw::{BoxError, Env, ErrorKind, Invocations, ScheduledController};

fn error(e: opngw::Error) -> Response {
    let status = match e.kind() {
        ErrorKind::ObjectNotFound | ErrorKind::KeyNotFound => StatusCode::NOT_FOUND,
        _ => StatusCode::BAD_GATEWAY,
    };
    (status, e.to_string()).into_response()
}

/// Streams an object of the bucket `files` (404 when missing).
async fn file(State(env): State<Env>, Path(key): Path<String>) -> Response {
    let files = match env.bucket("files") {
        Ok(f) => f,
        Err(e) => return error(e),
    };
    match files.get(&key, Default::default()).await {
        Ok(object) => {
            let content_type = object
                .http_metadata
                .content_type
                .clone()
                .unwrap_or("application/octet-stream".into());
            (
                [("content-type", content_type)],
                axum::body::Body::new(object.body),
            )
                .into_response()
        }
        Err(e) => error(e),
    }
}

/// Counts with SQLite.
async fn count(State(env): State<Env>) -> Response {
    let run = async {
        let db = env.sqlite("cache")?;
        db.exec("create table if not exists hits (n integer)")
            .await?;
        db.prepare("insert into hits (n) values (?)")
            .bind(1)
            .run()
            .await?;
        db.prepare("select count(*) as n from hits")
            .first_value::<i64>("n")
            .await
    };
    match run.await {
        Ok(n) => format!("{} hits\n", n.unwrap_or(0)).into_response(),
        Err(e) => error(e),
    }
}

fn checkout() -> Workflow {
    Workflow::new(|event: WorkflowEvent, step: Step| async move {
        let order: serde_json::Value = event.payload.clone();
        let reservation: String = step
            .run_with("reserve", StepConfig::retries(3), move || async move {
                Ok::<_, BoxError>(format!("reservation for {order}"))
            })
            .await?;
        step.sleep("cool-off", Duration::from_secs(60)).await?;
        let approval = step
            .wait_for_event::<serde_json::Value>(
                "approval",
                "approved",
                Some(Duration::from_secs(86_400)),
            )
            .await?;
        Ok::<_, BoxError>(
            serde_json::json!({ "reservation": reservation, "approved_by": approval.payload }),
        )
    })
}

#[tokio::main]
async fn main() -> Result<(), BoxError> {
    let env = Env::from_env()?;
    let invocations = Invocations::new()
        .scheduled(|fire: ScheduledController| async move {
            println!("cron {} fired", fire.cron);
            Ok::<_, BoxError>(())
        })
        .queue(|batch: MessageBatch| async move {
            for message in &batch.messages {
                println!("{}: {:?}", batch.queue, message.body());
                message.ack();
            }
            Ok::<_, BoxError>(())
        })
        .workflow(checkout());
    let app = Router::new()
        .route("/files/{*key}", get(file))
        .route("/count", get(count))
        .with_state(env)
        .layer(invocations.layer());
    let port = std::env::var("PORT").unwrap_or_else(|_| "8080".into());
    let listener = tokio::net::TcpListener::bind(format!("0.0.0.0:{port}")).await?;
    axum::serve(listener, app).await?;
    Ok(())
}
