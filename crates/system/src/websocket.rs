//! Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/client.rs and
//! codex-api/src/endpoint/responses_websocket.rs (Apache-2.0).
//! The TS loop chooses transport, retry, context and the list of tools.
//! Only a fully consumed stream may return its connection to the pool.
use crate::{Reply, api};
use anyhow::{Context, Result, bail};
use codex_api::{
    Reasoning, ReasoningContext, ResponsesApiRequest, ResponsesWebsocketClient,
    ResponsesWebsocketConnection, ResponsesWsRequest, create_text_param_for_request,
};
use codex_http_client::{HttpClientFactory, OutboundProxyPolicy};
use http::{HeaderMap, HeaderValue};
use serde_json::{Value, value::to_raw_value};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::Mutex;

#[derive(Default)]
pub struct Pool(Mutex<HashMap<String, ResponsesWebsocketConnection>>);

fn wire(mut body: Value) -> Result<ResponsesApiRequest> {
    let reason = &body["reasoning"];
    let reasoning = Reasoning {
        effort: serde_json::from_value(reason["effort"].clone())?,
        summary: serde_json::from_value(reason["summary"].clone())?,
        context: match reason["context"].as_str() {
            None => None,
            Some("all_turns") => Some(ReasoningContext::AllTurns),
            Some("current_turn") => Some(ReasoningContext::CurrentTurn),
            Some("auto") => Some(ReasoningContext::Auto),
            _ => bail!("unsupported reasoning context"),
        },
    };
    let text = &body["text"];
    let controls = create_text_param_for_request(
        serde_json::from_value(text["verbosity"].clone())?,
        &text["format"].get("schema").cloned(),
        true,
    );
    let tools = body
        .get("tools")
        .map(to_raw_value)
        .transpose()?
        .map(|raw| Arc::<serde_json::value::RawValue>::from(raw).into());
    Ok(ResponsesApiRequest {
        model: serde_json::from_value(body["model"].take())?,
        stream: true,
        service_tier: serde_json::from_value(body["service_tier"].take())?,
        input: serde_json::from_value(body["input"].take())?,
        tools,
        tool_choice: "auto".to_owned(),
        parallel_tool_calls: body["parallel_tool_calls"].as_bool().unwrap_or(false),
        reasoning: Some(reasoning),
        store: false,
        stream_options: None,
        include: serde_json::from_value(body["include"].take())?,
        prompt_cache_key: serde_json::from_value(body["prompt_cache_key"].take())?,
        prompt_cache_options: None,
        text: controls,
        client_metadata: serde_json::from_value(body["client_metadata"].take())?,
        access_programs: None,
        request_country: Default::default(),
    })
}

impl Pool {
    pub async fn send(
        &self,
        client: ResponsesWebsocketClient,
        mut headers: HeaderMap,
        body: Value,
        reply: &Reply,
    ) -> Result<Value> {
        let thread = body["client_metadata"]["thread_id"]
            .as_str()
            .context("missing thread id")?
            .to_owned();
        let request =
            wire(body).map_err(|_| anyhow::anyhow!("Responses websocket input unsupported"))?;
        let prior = self.0.lock().await.remove(&thread);
        let (connection, reused) = match prior {
            Some(c) if !c.is_closed().await => (c, true),
            _ => {
                headers.insert(
                    "openai-beta",
                    HeaderValue::from_static("responses_websockets=2026-02-06"),
                );
                let factory = HttpClientFactory::new(OutboundProxyPolicy::ReqwestDefault);
                let connect = client.connect(&factory, headers, HeaderMap::new(), None, None);
                let Ok(Ok(c)) = tokio::time::timeout(Duration::from_secs(15), connect).await else {
                    // No response.create was sent. The TS client can try HTTP exactly once.
                    bail!("Responses websocket handshake unavailable");
                };
                (c, false)
            }
        };
        let ws = ResponsesWsRequest::ResponseCreate((&request).into());
        let stream = connection
            .stream_request(ws, reused, None)
            .await
            .map_err(api::translate)?;
        let complete = api::forward(stream, reply).await?;
        let mut pool = self.0.lock().await;
        if pool.len() < 12 {
            pool.insert(thread, connection);
        }
        Ok(complete)
    }
}
