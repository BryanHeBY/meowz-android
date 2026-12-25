// The normal API historically had no backend field. An explicit trial request
// must never be silently sent into that legacy overlay or the ordinary proxy.
use anyhow::{bail, ensure, Result};
use serde_json::Value;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum RequestedBackend {
    Incumbent,
    RustTierOne,
}

pub(crate) fn parse(plan: &Value) -> Result<RequestedBackend> {
    ensure!(plan.is_object(), "invalid Android VPN attachment plan");
    match plan.get("overlay_backend") {
        None => Ok(RequestedBackend::Incumbent),
        Some(Value::String(s)) if s == "legacy-zerotier" => Ok(RequestedBackend::Incumbent),
        Some(Value::String(s)) if s == "rusttier-one" => Ok(RequestedBackend::RustTierOne),
        Some(_) => bail!("unsupported Android VPN overlay backend"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn rejects_ambiguous_explicit_overlay_requests() {
        assert_eq!(parse(&json!({})).unwrap(), RequestedBackend::Incumbent);
        assert_eq!(
            parse(&json!({"overlay_backend":"legacy-zerotier"})).unwrap(),
            RequestedBackend::Incumbent
        );
        assert_eq!(
            parse(&json!({"overlay_backend":"rusttier-one"})).unwrap(),
            RequestedBackend::RustTierOne
        );
        for explicit in [json!(null), json!(true), json!("rusttier"), json!("")] {
            assert!(parse(&json!({"overlay_backend":explicit})).is_err());
        }
    }
}
