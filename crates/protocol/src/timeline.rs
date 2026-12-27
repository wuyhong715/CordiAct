//! Compact rendering for the current conversation only. History stays verbatim.
use crate::Event;
use std::collections::{HashMap, HashSet};

pub enum Activity<'a> {
    Event(&'a Event),
    ModelCalls(Vec<&'a Event>),
}

fn operation_id(text: &str) -> Option<&str> {
    // Command output can span lines. Errors follow the ID on a new line.
    let (_, tail) = text.rsplit_once(" · ")?;
    let id = tail.lines().next()?;
    (id.len() == 32 && id.bytes().all(|c| c.is_ascii_hexdigit())).then_some(id)
}

fn is_model_receipt(e: &Event) -> bool {
    // Keep team members' individual, attributed receipts in the timeline.
    e.kind == "ok"
        && operation_id(&e.text).is_some()
        && e.text
            .strip_prefix("模型已完成 · ")
            .and_then(|s| s.split_once(" 项工具调用 · "))
            .is_some_and(|(count, id)| count.parse::<usize>().is_ok() && id.len() == 32)
}

pub fn timeline(events: &[Event]) -> Vec<Activity<'_>> {
    let mut settled = HashSet::new();
    let mut groups: HashMap<&str, usize> = HashMap::new();
    let mut rows = Vec::with_capacity(events.len());
    for e in events.iter().rev() {
        if let Some(id) = operation_id(&e.text) {
            let key = (e.turn.as_str(), id);
            match e.kind.as_str() {
                "started" if settled.contains(&key) => continue,
                "ok" | "denied" | "failed" | "conflict" | "unknown" => {
                    settled.insert(key);
                }
                _ => {}
            }
        }
        if is_model_receipt(e) {
            // Place the summary at the last successful call in this turn.
            let index = *groups.entry(&e.turn).or_insert_with(|| {
                rows.push(Activity::ModelCalls(Vec::new()));
                rows.len() - 1
            });
            if let Activity::ModelCalls(group) = &mut rows[index] {
                group.push(e);
            }
        } else {
            rows.push(Activity::Event(e));
        }
    }
    rows.reverse();
    for row in &mut rows {
        if let Activity::ModelCalls(calls) = row {
            calls.reverse();
        }
    }
    rows
}

#[cfg(test)]
mod tests {
    use super::*;

    fn event(seq: usize, turn: &str, kind: &str, text: &str) -> Event {
        Event {
            seq: seq.to_string(),
            turn: turn.into(),
            kind: kind.into(),
            text: text.into(),
            time: 0,
        }
    }

    #[test]
    fn only_successful_model_receipts_from_one_turn_are_grouped() {
        let first = format!("模型已完成 · 2 项工具调用 · {}", crate::id());
        let last = format!("模型已完成 · 0 项工具调用 · {}", crate::id());
        let events = [
            event(1, "a", "ok", &first),
            event(2, "a", "failed", "请求模型失败"),
            event(3, "a", "ok", &format!("[reader · #1] {first}")),
            event(4, "a", "ok", &last),
            event(5, "a", "assistant", &first),
            event(6, "b", "ok", &first),
        ];
        let rows = timeline(&events);
        assert!(matches!(rows.as_slice(), [
            Activity::Event(failed),Activity::Event(member),Activity::ModelCalls(group),
            Activity::Event(reply),Activity::ModelCalls(other)
        ] if failed.seq == "2" && member.seq == "3" && group.len() == 2
            && group[0].seq == "1" && group[1].seq == "4" && reply.seq == "5" && other.len() == 1));
    }

    #[test]
    fn only_a_later_receipt_for_the_exact_operation_suppresses_its_start() {
        let text = format!("运行命令 · {}", crate::id());
        let events = [
            event(1, "a", "started", &text),
            event(2, "a", "assistant", &text),
            event(3, "b", "started", &text),
            event(4, "b", "failed", &format!("{text}\n失败")),
            event(5, "b", "started", &text),
        ];
        let rows = timeline(&events);
        assert_eq!(
            rows.iter()
                .map(|row| match row {
                    Activity::Event(e) => e.seq.as_str(),
                    Activity::ModelCalls(_) => unreachable!(),
                })
                .collect::<Vec<_>>(),
            ["1", "2", "4", "5"]
        );
    }
}
