//! Both clients rank the same live plugin actions. No execution side effects.
use crate::Action;

pub fn command_prefix(draft: &str) -> Option<&str> {
    draft
        .strip_prefix('/')
        .filter(|s| !s.contains(char::is_whitespace))
}

pub fn match_actions<'a>(actions: &'a [Action], query: &str) -> Vec<&'a Action> {
    let q = query.trim().trim_start_matches('/').to_lowercase();
    let mut found = Vec::new();
    for a in actions {
        let id = a.id.to_lowercase();
        let rank = if q.is_empty() || id == q {
            0
        } else if id.starts_with(&q) {
            1
        } else if id.contains(&q) || a.title.to_lowercase().contains(&q) {
            2
        } else if a.description.to_lowercase().contains(&q) {
            3
        } else {
            continue;
        };
        found.push((rank, a));
    }
    found.sort_by_key(|(rank, _)| *rank);
    found.into_iter().map(|(_, action)| action).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ranks_ids_before_descriptions_and_keeps_drafts() {
        let actions = [
            Action {
                id: "usage".into(),
                title: "说明".into(),
                description: "run 或 run-test".into(),
            },
            Action {
                id: "run-test".into(),
                title: "运行测试".into(),
                description: "".into(),
            },
            Action {
                id: "run".into(),
                title: "运行程序".into(),
                description: "".into(),
            },
        ];
        assert_eq!(
            match_actions(&actions, "/RUN")
                .iter()
                .map(|a| a.id.as_str())
                .collect::<Vec<_>>(),
            ["run", "run-test", "usage"]
        );
        assert_eq!(match_actions(&actions, "测试")[0].id, "run-test");
        assert_eq!(command_prefix("/ru"), Some("ru"));
        assert_eq!(command_prefix("/run date"), None);
        assert_eq!(command_prefix("fix this"), None);
    }
}
