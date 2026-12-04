"""A FastAPI application on opngw: routes use the bindings, and opngw's invocations (cron
fires, queue batches, workflow calls) are answered in front of it.

    pip install opngw-sdk fastapi uvicorn
    uvicorn fastapi_app:app --host 0.0.0.0 --port 8080
"""

from __future__ import annotations

from typing import Any

from fastapi import FastAPI, HTTPException

import opngw
from opngw import AsyncStep, MessageBatch, ScheduledController, WorkflowEvent

env = opngw.aio.from_env()  # OPNGW_BINDINGS_URL, OPNGW_BINDINGS
api = FastAPI()


@api.get("/carts/{cart_id}")
async def cart(cart_id: int) -> dict[str, Any]:
    row = (
        await env.sqlite("cache").prepare("select * from carts where id = ?").bind(cart_id).first()
    )
    if row is None:
        raise HTTPException(404)
    return dict(row)


@api.post("/orders/{order_id}")
async def order(order_id: str) -> dict[str, str]:
    instance = await env.workflow("checkout").create(
        id=f"order-{order_id}", params={"order": order_id}
    )
    return {"instance": instance.id}


async def clean_up(controller: ScheduledController) -> None:
    await (
        env.sqlite("cache")
        .prepare("delete from carts where updated_at < ?")
        .bind(controller.scheduled_time.isoformat())
        .run()
    )


async def ship(batch: MessageBatch) -> None:
    for message in batch.messages:
        await env.kv("config").put(f"shipped/{message.id}", "1", expiration_ttl=86400)
        message.ack()


async def checkout(event: WorkflowEvent, step: AsyncStep) -> Any:
    reservation = await step.do("reserve", lambda: {"order": event.payload["order"]})
    await step.sleep("cool-off", "10 minutes")
    approval = await step.wait_for_event("approval", type="approved", timeout="1 day")
    return {"reservation": reservation, "approved_by": approval.payload}


# uvicorn serves this: invocations on /.opngw/v1/*, everything else goes to FastAPI.
app = opngw.Invocations(scheduled=clean_up, queue=ship, workflow=checkout).asgi(api)
