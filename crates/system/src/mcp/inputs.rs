// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/codex-mcp/src/elicitation.rs
// and rmcp-client/src/elicitation_client_service.rs (Apache-2.0).
use crate::Reply;
use anyhow::{Context, Result, bail};
use codex_rmcp_client::{Elicitation, ElicitationAction, ElicitationResponse, SendElicitation};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;
use tokio::sync::{mpsc, oneshot};

type Answer = oneshot::Sender<ElicitationResponse>;
struct Route {
    prompts: Option<mpsc::Sender<(Value, Answer)>>,
    pending: Option<(u64, Answer)>,
}

#[derive(Default)]
pub(super) struct Inputs(Mutex<BTreeMap<u64, Route>>);

struct Lease<'a>(&'a Inputs, u64);
impl Drop for Lease<'_> {
    fn drop(&mut self) {
        if let Ok(mut routes) = self.0.routes() {
            routes.remove(&self.1);
        }
    }
}

fn decline() -> ElicitationResponse {
    ElicitationResponse {
        action: ElicitationAction::Decline,
        content: None,
        meta: None,
    }
}

impl Inputs {
    fn routes(&self) -> Result<MutexGuard<'_, BTreeMap<u64, Route>>> {
        self.0
            .lock()
            .map_err(|_| anyhow::anyhow!("MCP unavailable"))
    }

    // Protocol 2025-06-18 has a connection-wide callback. Its server-supplied
    // request id is not a tool call id. Never guess among concurrent calls.
    pub(super) fn handler(self: &Arc<Self>) -> SendElicitation {
        let inputs = self.clone();
        Box::new(move |_, mut request| {
            let sender = inputs.routes().ok().and_then(|routes| {
                if routes.len() != 1 {
                    return None;
                }
                routes.values().next()?.prompts.clone()
            });
            Box::pin(async move {
                request.take_traceparent();
                let (Some(sender), Elicitation::Mcp(params)) = (sender, request) else {
                    return Ok(decline());
                };
                let (tx, rx) = oneshot::channel();
                let value = serde_json::to_value(params)?;
                if sender.try_send((value, tx)).is_err() {
                    return Ok(decline());
                }
                Ok(rx.await.unwrap_or_else(|_| decline()))
            })
        })
    }

    pub(super) fn answer(&self, params: Value) -> Result<Value> {
        let call = params["call"].as_u64().context("invalid MCP call id")?;
        let id = params["id"].as_u64().context("invalid MCP input id")?;
        let response = serde_json::from_value(params["response"].clone())
            .map_err(|_| anyhow::anyhow!("invalid MCP input response"))?;
        if let Some(route) = self.routes()?.get_mut(&call)
            && route.pending.as_ref().is_some_and(|(key, _)| *key == id)
            && let Some((_, tx)) = route.pending.take()
        {
            return Ok(Value::Bool(tx.send(response).is_ok()));
        }
        Ok(Value::Bool(false))
    }

    pub(super) async fn during<T>(
        &self,
        reply: &Reply,
        interactive: bool,
        operation: impl Future<Output = Result<T>>,
    ) -> Result<T> {
        let call = reply.id;
        let (tx, mut prompts) = mpsc::channel(4);
        let route = Route {
            prompts: interactive.then_some(tx),
            pending: None,
        };
        self.routes()?.insert(call, route);
        let _lease = Lease(self, call);
        // Only this future can emit events, and it is dropped on interruption,
        // failure or completion. No callback can write a late stdio frame.
        let forward = async {
            let mut id = 0u64;
            while let Some((params, mut answer)) = prompts.recv().await {
                if answer.is_closed() {
                    continue;
                }
                id += 1;
                let (tx, rx) = oneshot::channel();
                self.routes()?
                    .get_mut(&call)
                    .context("MCP call closed")?
                    .pending = Some((id, tx));
                reply
                    .event(json!({"type":"input","call":call,"id":id,"params":params}))
                    .await?;
                tokio::select! {
                    result = rx => { let _ = answer.send(result.unwrap_or_else(|_| decline())); }
                    _ = answer.closed() => {}
                    _ = tokio::time::sleep(Duration::from_secs(600)) => { let _ = answer.send(decline()); }
                }
                reply
                    .event(json!({"type":"closed","call":call,"id":id}))
                    .await?;
            }
            bail!("MCP input service closed")
        };
        tokio::select! {
            result = operation => result,
            result = forward, if interactive => result,
        }
    }
}
