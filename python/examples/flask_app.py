"""A Flask application on opngw: routes use the bindings, and opngw's invocations (cron fires,
queue batches, workflow calls) are answered in front of it.

    pip install opngw-sdk flask gunicorn
    gunicorn flask_app:app --bind 0.0.0.0:8080
"""

from __future__ import annotations

from typing import Any

from flask import Flask, abort, request

import opngw
from opngw import MessageBatch, ScheduledController, Step, WorkflowEvent

env = opngw.from_env()  # OPNGW_BINDINGS_URL, OPNGW_BINDINGS
app = Flask(__name__)


@app.get("/files/<path:key>")
def download(key: str) -> Any:
    try:
        obj = env.bucket("files").get(key)
    except opngw.ObjectNotFoundError:
        abort(404)
    return app.response_class(obj.body.iter_chunks(), headers=obj.http_metadata.headers())


@app.put("/files/<path:key>")
def upload(key: str) -> dict[str, Any]:
    stored = env.bucket("files").put(key, request.stream, size=request.content_length)
    return {"key": stored.key, "etag": stored.etag}


def clean_up(controller: ScheduledController) -> None:
    env.sqlite("cache").prepare("delete from carts where updated_at < ?").bind(
        controller.scheduled_time
    ).run()


def ship(batch: MessageBatch) -> None:
    for message in batch.messages:
        if message.attempts > 3:
            env.queue("jobs-dlq").send(message.body)  # park it, then acknowledge
        message.ack()


def checkout(event: WorkflowEvent, step: Step) -> Any:
    reservation = step.do("reserve", lambda: {"order": event.payload["order"]})
    step.sleep("cool-off", "10 minutes")
    approval = step.wait_for_event("approval", type="approved", timeout="1 day")
    return {"reservation": reservation, "approved_by": approval.payload}


# Invocations on /.opngw/v1/*, everything else goes to Flask.
app.wsgi_app = opngw.Invocations(scheduled=clean_up, queue=ship, workflow=checkout).wsgi(  # type: ignore[method-assign]
    app.wsgi_app
)
