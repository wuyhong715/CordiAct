//! Model transport. Response items and encrypted reasoning stay in this
//! per-turn cache. JavaScript only receives text, calls and opaque step IDs.
use crate::{
    auth::{Auth, RESPONSES},
    io,
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{Provider, Settings, id};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashSet},
    time::Duration,
};

pub const STEPS: usize = 12;
const MAX: usize = 4 * 1024 * 1024;
const NAMESPACE: &str = "cordiact";
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Input {
    instructions: String,
    messages: Vec<Message>,
    tools: Vec<Tool>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields, tag = "role", rename_all = "lowercase")]
enum Message {
    User { content: String },
    Assistant { content: String },
    Response { step: String },
    Tool { id: String, content: String },
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Tool {
    name: String,
    description: String,
    parameters: Value,
}
#[derive(Serialize, Default, Clone)]
struct Call {
    id: String,
    name: String,
    arguments: String,
}
#[derive(Default)]
struct Step {
    text: String,
    calls: Vec<Call>,
    items: Vec<Value>,
    usage: Value,
}
#[derive(Default)]
pub struct Conversation {
    history: Vec<(String, Step)>,
}

fn payload(p: Provider, model: &str, input: Input, history: &[(String, Step)]) -> Result<Value> {
    let chat = p == Provider::Chatgpt;
    ensure!(p != Provider::Offline, "请先选择在线模型");
    ensure!(
        input.tools.len() <= 96 && input.messages.len() <= 512 && !input.messages.is_empty(),
        "请求项目数量超限"
    );
    let mut names = HashSet::new();
    let mut tools = vec![];
    for t in input.tools {
        ensure!(
            io::name(&t.name)
                && names.insert(t.name.clone())
                && t.parameters["type"] == "object"
                && t.description.len() <= 4096,
            "工具定义无效"
        );
        let f = json!({"name":t.name,"description":t.description,"parameters":t.parameters});
        tools.push(if chat{json!({"type":"function","name":t.name,"description":t.description,"parameters":t.parameters,"strict":false})}
            else{json!({"type":"function","function":f})});
    }
    let mut messages = vec![];
    if !chat {
        messages.push(json!({"role":"system","content":input.instructions}));
    }
    let mut next = history.iter();
    let mut pending = HashSet::new();
    for m in input.messages {
        ensure!(
            pending.is_empty() || matches!(m, Message::Tool { .. }),
            "未补齐工具回执"
        );
        match m {
            Message::User { content } => messages.push(json!({"role":"user","content":content})),
            Message::Assistant { content } => {
                messages.push(json!({"role":"assistant","content":content}))
            }
            Message::Response { step } => {
                let (key, s) = next.next().context("多余的响应引用")?;
                ensure!(*key == step, "历史步骤不匹配");
                messages.extend(s.items.iter().cloned());
                pending.extend(s.calls.iter().map(|c| c.id.as_str()));
            }
            Message::Tool { id, content } => {
                ensure!(pending.remove(id.as_str()), "无对应模型调用或回执重复");
                messages.push(if chat {
                    json!({"type":"function_call_output","call_id":id,"output":content})
                } else {
                    json!({"role":"tool","tool_call_id":id,"content":content})
                });
            }
        }
    }
    ensure!(
        pending.is_empty() && next.next().is_none(),
        "历史消息不完整"
    );
    let mut body = if chat {
        json!({"model":model,"instructions":input.instructions,"input":messages,"stream":true,"store":false,"include":["reasoning.encrypted_content"]})
    } else {
        json!({"model":model,"messages":messages,"stream":true})
    };
    if !tools.is_empty() {
        body["tools"] = if chat {
            json!([{"type":"namespace","name":NAMESPACE,"description":"Local tools managed by CordiAct.","tools":tools}])
        } else {
            Value::Array(tools)
        };
    }
    ensure!(
        serde_json::to_vec(&body)?.len() <= MAX,
        "模型上下文过大，请开始新会话"
    );
    Ok(body)
}

fn plain(v: &Value) -> &str {
    v.as_str()
        .filter(|s| {
            s.len() <= 128
                && s.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-.[]".contains(&b))
        })
        .unwrap_or("unknown")
}
fn service_error(v: &Value) -> String {
    let e = if v["response"]["error"].is_object() {
        &v["response"]["error"]
    } else if v["error"].is_object() {
        &v["error"]
    } else {
        v
    };
    let code = plain(&e["code"]);
    let note = match code {
        "subscription_sharing_usage_limit_exceeded" => "套餐使用受限，请用 /usage 查看用量",
        "subscription_sharing_user_not_eligible" => "此账号或工作区无法使用套餐",
        "subscription_sharing_usage_unavailable" | "subscription_sharing_user_unavailable" => {
            "暂时无法核对套餐信息，请稍后重试"
        }
        "subscription_sharing_unsupported_capability"
        | "subscription_sharing_route_not_supported" => "当前接口或模型不支持此能力",
        "subscription_sharing_invalid_user"
        | "chatpass_v2_scope_not_authorized"
        | "chatpass_v2_invalid_authorization_context" => "请核对账号与套餐授权",
        _ => "模型请求失败，未自动切换费用来源",
    };
    format!("{note} · {code} · 参数 {}", plain(&e["param"]))
}
async fn check_status(mut r: reqwest::Response) -> Result<reqwest::Response> {
    if r.status().is_success() {
        return Ok(r);
    }
    let status = r.status().as_u16();
    let rid = r
        .headers()
        .get("x-request-id")
        .and_then(|h| h.to_str().ok())
        .unwrap_or_default()
        .to_string();
    let mut bytes = vec![];
    while let Ok(Some(chunk)) = r.chunk().await {
        if bytes.len() + chunk.len() > 16384 {
            break;
        }
        bytes.extend_from_slice(&chunk);
    }
    let data: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    let shape = if data.get("error").is_some() {
        "error"
    } else if data.get("detail").is_some() {
        "detail"
    } else {
        "other"
    };
    let label = match status {
        401 => "身份或授权未被接受",
        403 => "访问受限",
        429 => "已达限额",
        503 => "服务暂不可用",
        _ => "请求失败",
    };
    bail!(
        "{label} HTTP {status} ({shape}) · {} · {}",
        service_error(&data),
        plain(&Value::String(rid))
    )
}
fn required<'a>(v: &'a Value, k: &str) -> Result<&'a str> {
    v[k].as_str().with_context(|| format!("模型响应缺少 {k}"))
}
fn responses(v: &Value) -> Result<Step> {
    ensure!(
        v["status"] == "completed" && v["error"].is_null() && v["incomplete_details"].is_null(),
        "响应未成功完成"
    );
    let output = v["output"].as_array().context("缺少响应项目")?;
    let mut step = Step {
        items: output.clone(),
        usage: v["usage"].clone(),
        ..Step::default()
    };
    for item in output {
        ensure!(
            item["status"].is_null() || item["status"] == "completed",
            "响应项目未完成"
        );
        match required(item, "type")? {
            "reasoning" => {}
            "message" => {
                ensure!(item["role"] == "assistant", "消息身份不匹配");
                for part in item["content"].as_array().context("无响应内容")? {
                    step.text.push_str(match required(part, "type")? {
                        "output_text" => required(part, "text")?,
                        "refusal" => required(part, "refusal")?,
                        _ => bail!("不支持的输出内容"),
                    });
                }
            }
            "function_call" => {
                ensure!(item["namespace"] == NAMESPACE, "工具命名空间不匹配");
                step.calls.push(Call {
                    id: required(item, "call_id")?.into(),
                    name: required(item, "name")?.into(),
                    arguments: required(item, "arguments")?.into(),
                });
            }
            _ => bail!("不支持的响应项目"),
        }
    }
    Ok(step)
}

#[derive(Default)]
struct Completion {
    text: String,
    calls: BTreeMap<usize, Call>,
    finish: Option<String>,
    usage: Value,
}
impl Completion {
    fn push(&mut self, v: &Value, streaming: bool, mut progress: impl FnMut(&str)) -> Result<()> {
        if !v["error"].is_null() {
            bail!("{}", service_error(v));
        }
        if !v["usage"].is_null() {
            self.usage = v["usage"].clone();
        }
        let choices = v["choices"].as_array().context("模型未返回 choices")?;
        if choices.is_empty() && !v["usage"].is_null() {
            return Ok(());
        }
        ensure!(
            choices.len() == 1 && self.finish.is_none(),
            "响应分支过多或已结束"
        );
        let c = &choices[0];
        let msg = &c[if streaming { "delta" } else { "message" }];
        if let Some(s) = msg["content"].as_str() {
            self.text.push_str(s);
            progress(s);
        }
        if let Some(calls) = msg["tool_calls"].as_array() {
            for (index, part) in calls.iter().enumerate() {
                let i = if streaming {
                    part["index"].as_u64().context("缺少调用索引")? as usize
                } else {
                    index
                };
                ensure!(
                    i < 32 && (part["type"].is_null() || part["type"] == "function"),
                    "工具调用无效"
                );
                let call = self.calls.entry(i).or_default();
                call.id.push_str(part["id"].as_str().unwrap_or_default());
                call.name
                    .push_str(part["function"]["name"].as_str().unwrap_or_default());
                call.arguments
                    .push_str(part["function"]["arguments"].as_str().unwrap_or_default());
            }
        }
        if let Some(reason) = c["finish_reason"].as_str() {
            self.finish = Some(reason.into());
        }
        Ok(())
    }
    fn done(self) -> Result<Step> {
        ensure!(
            matches!(
                (
                    &*self.finish.context("模型响应没有完成标记")?,
                    self.calls.is_empty()
                ),
                ("stop", true) | ("tool_calls", false)
            ),
            "模型输出截断、被过滤或工具调用未完成"
        );
        let mut message = json!({"role":"assistant","content":self.text});
        let calls: Vec<_> = self.calls.into_values().collect();
        if !calls.is_empty() {
            message["tool_calls"]=calls.iter().map(|c|json!({"id":c.id,"type":"function","function":{"name":c.name,"arguments":c.arguments}})).collect();
        }
        Ok(Step {
            text: self.text,
            calls,
            items: vec![message],
            usage: self.usage,
        })
    }
}

/// Byte-oriented splitting keeps incomplete UTF-8 and unfinished tool JSON
/// out of the parser until a full SSE event arrives.
#[derive(Default)]
struct Events {
    line: Vec<u8>,
    data: Vec<u8>,
    total: usize,
}
impl Events {
    fn push(&mut self, chunk: &[u8]) -> Result<Vec<Vec<u8>>> {
        self.total += chunk.len();
        ensure!(self.total <= 8 * MAX, "模型流超出上限");
        let mut events = vec![];
        for &byte in chunk {
            if byte != b'\n' {
                ensure!(self.line.len() <= MAX, "模型事件过大");
                self.line.push(byte);
                continue;
            }
            if self.line.last() == Some(&b'\r') {
                self.line.pop();
            }
            if self.line.is_empty() {
                if !self.data.is_empty() {
                    events.push(std::mem::take(&mut self.data));
                }
            } else if let Some(v) = self.line.strip_prefix(b"data:") {
                if !self.data.is_empty() {
                    self.data.push(b'\n');
                }
                self.data
                    .extend_from_slice(v.strip_prefix(b" ").unwrap_or(v));
                ensure!(self.data.len() <= MAX, "模型事件过大");
            }
            self.line.clear();
        }
        Ok(events)
    }
}
fn siwc_event(v: &Value, mut progress: impl FnMut(&str)) -> Result<Option<Step>> {
    match required(v, "type")? {
        "response.output_text.delta" => progress(required(v, "delta")?),
        "response.completed" => return Ok(Some(responses(&v["response"])?)),
        "response.failed" | "response.incomplete" | "error" => bail!("{}", service_error(v)),
        _ => {}
    }
    Ok(None)
}
async fn collect(
    mut response: reqwest::Response,
    chat: bool,
    mut progress: impl FnMut(&str),
) -> Result<Step> {
    let mut completion = Completion::default();
    let content_type = response
        .headers()
        .get("content-type")
        .and_then(|s| s.to_str().ok())
        .unwrap_or_default();
    if !chat && content_type.starts_with("application/json") {
        completion.push(&io::json(response).await?, false, progress)?;
        return completion.done();
    }
    ensure!(
        content_type.starts_with("text/event-stream"),
        "服务没有返回 SSE 流"
    );
    let mut stream = Events::default();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|_| anyhow::anyhow!("模型流中断，可能已产生用量"))?
    {
        for data in stream.push(&chunk)? {
            if data == b"[DONE]" {
                ensure!(!chat, "未收到 response.completed");
                return completion.done();
            }
            let v: Value = serde_json::from_slice(&data).context("无法解析模型事件")?;
            if chat {
                if let Some(step) = siwc_event(&v, &mut progress)? {
                    return Ok(step);
                }
            } else {
                completion.push(&v, true, &mut progress)?;
            }
        }
    }
    bail!("模型流提前断开，未执行未确认的工具，可能已产生用量")
}
impl Conversation {
    pub async fn request(
        &mut self,
        auth: &std::sync::Arc<Auth>,
        settings: &Settings,
        route: &str,
        data: Value,
        progress: impl FnMut(&str),
    ) -> Result<(Value, Value)> {
        ensure!(self.history.len() < STEPS, "已达本轮请求上限");
        let input: Input = serde_json::from_value(data)?;
        let names: HashSet<String> = input.tools.iter().map(|t| t.name.clone()).collect();
        let body = payload(settings.provider, &settings.model, input, &self.history)?;
        let chat = settings.provider == Provider::Chatgpt;
        let key = auth.authorize(settings.provider, route).await?;
        let endpoint = if chat { RESPONSES } else { &auth.endpoint };
        let mut req = auth
            .http
            .post(endpoint)
            .timeout(Duration::from_secs(180))
            .json(&body);
        if let Some(key) = key {
            req = req.bearer_auth(key);
        }
        let response = req
            .send()
            .await
            .map_err(|_| anyhow::anyhow!("模型请求未确认，可能产生用量，未重试"))?;
        let step = collect(check_status(response).await?, chat, progress).await?;
        ensure!(
            !step.text.trim().is_empty() || !step.calls.is_empty(),
            "模型未返回有效内容"
        );
        ensure!(
            step.calls.len() <= 32 && step.text.len() <= 128 * 1024,
            "模型输出过大"
        );
        let mut ids = HashSet::new();
        for c in &step.calls {
            ensure!(
                !c.id.is_empty()
                    && c.id.len() <= 192
                    && ids.insert(&c.id)
                    && names.contains(&c.name),
                "模型返回无效、未注册或重复调用"
            );
            ensure!(
                !self
                    .history
                    .iter()
                    .any(|(_, s)| s.calls.iter().any(|prev| prev.id == c.id)),
                "模型工具调用 ID 重复"
            );
            ensure!(
                serde_json::from_str::<Value>(&c.arguments)?.is_object(),
                "工具参数无效"
            );
        }
        let key = id();
        let result = json!({"step":key,"text":step.text,"calls":step.calls});
        ensure!(
            serde_json::to_vec(&result)?.len() <= 512 * 1024,
            "模型回执过大"
        );
        let usage = json!({"calls":step.calls.len(),"input_tokens":step.usage["input_tokens"].as_u64().or_else(||step.usage["prompt_tokens"].as_u64()),"output_tokens":step.usage["output_tokens"].as_u64().or_else(||step.usage["completion_tokens"].as_u64())});
        self.history.push((key, step));
        Ok((result, usage))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn split_utf8_and_incomplete_siwc_are_never_tools() -> Result<()> {
        let data = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"中\"}\r\n\r\ndata: {\"type\":\"response.incomplete\"}\n\n";
        let mut stream = Events::default();
        let mut events = vec![];
        for &b in data.as_bytes() {
            events.extend(stream.push(&[b])?);
        }
        assert_eq!(events.len(), 2);
        let mut streamed = String::new();
        assert!(
            siwc_event(&serde_json::from_slice(&events[0])?, |s| streamed
                .push_str(s))?
            .is_none()
        );
        assert_eq!(streamed, "中");
        assert!(siwc_event(&serde_json::from_slice(&events[1])?, |_| {}).is_err());
        let error = json!({"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}});
        assert!(
            siwc_event(&error, |_| {})
                .err()
                .unwrap()
                .to_string()
                .contains("/usage")
        );
        Ok(())
    }
    #[test]
    fn siwc_replays_output_only_through_opaque_references() -> Result<()> {
        let step = responses(&json!({"status":"completed","output":[
            {"type":"reasoning","encrypted_content":"fixture"},
            {"type":"function_call","namespace":"cordiact","call_id":"call","arguments":"{}","name":"list_files"}
        ]}))?;
        let history = vec![("1".into(), step)];
        let mut data = json!({"instructions":"inspect","messages":[{"role":"user","content":"task"},{"role":"response","step":"1"},{"role":"tool","id":"call","content":"[]"}],"tools":[{"name":"list_files","description":"list","parameters":{"type":"object"}}]});
        let value = payload(
            Provider::Chatgpt,
            "test",
            serde_json::from_value(data.clone())?,
            &history,
        )?;
        assert_eq!(value["store"], false);
        assert_eq!(value["stream"], true);
        assert_eq!(value["input"][1]["encrypted_content"], "fixture");
        assert_eq!(value["input"][3]["call_id"], "call");
        assert_eq!(value["tools"][0]["type"], "namespace");
        assert!(value.get("previous_response_id").is_none());
        data["messages"][2]["id"] = "bad".into();
        assert!(
            payload(
                Provider::Chatgpt,
                "test",
                serde_json::from_value(data)?,
                &history
            )
            .is_err()
        );
        Ok(())
    }
    #[test]
    fn partial_tool_calls_are_assembled_before_dispatch() -> Result<()> {
        let mut c = Completion::default();
        for part in [
            json!({"index":0,"type":"function","id":"a","function":{"name":"read_file","arguments":"{\"p"}}),
            json!({"index":0,"function":{"arguments":"ath\":\"x\"}"}}),
        ] {
            c.push(
                &json!({"choices":[{"delta":{"tool_calls":[part]}}]}),
                true,
                |_| {},
            )?;
        }
        c.push(
            &json!({"choices":[{"delta":{},"finish_reason":"tool_calls"}]}),
            true,
            |_| {},
        )?;
        assert_eq!(c.done()?.calls[0].arguments, r#"{"path":"x"}"#);
        Ok(())
    }
}
