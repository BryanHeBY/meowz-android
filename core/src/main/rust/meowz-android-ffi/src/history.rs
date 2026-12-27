use crate::{ffi::*, read, string, Run, RUN};
use jni::{
    objects::{JClass, JString},
    sys::{jboolean, jint, jlong, jstring, JNI_FALSE},
    JNIEnv,
};
use parking_lot::Mutex;
use serde_json::{json, Map, Value};
use std::{cell::Cell, ffi::c_char};

const INVALID: meowz_status = MEOWZ_INVALID as _;

struct TrafficContext {
    label: String,
    offset: i32,
    next: i64,
    next_offset: i32,
}

static TRAFFIC: Mutex<TrafficContext> = Mutex::new(TrafficContext {
    label: String::new(),
    offset: 0,
    next: 0,
    next_offset: 0,
});

pub fn set_label(label: &str) {
    TRAFFIC.lock().label = label.to_owned();
}

pub fn apply_context(run: &Run) {
    let traffic = TRAFFIC.lock();
    unsafe {
        meowz_engine_set_traffic_context(
            run.engine,
            run.network_generation,
            input(&traffic.label),
            traffic.offset,
            traffic.next,
            traffic.next_offset,
        )
    };
}

fn error(error: impl std::fmt::Display) -> String {
    json!({"error": error.to_string()}).to_string()
}

core_jni! { fn nativeReadLogbook(mut env: JNIEnv, _class: JClass, home: JString, before: jlong,
    since: jlong, limit: jint, level: JString, kind: JString) -> jstring {
    let result = (|| -> anyhow::Result<String> {
        let home = read(&mut env, &home)?;
        let mut query = Map::new();
        for (key, n) in [("before", before), ("since", since), ("limit", i64::from(limit))] {
            if n > 0 { query.insert(key.into(), json!(n)); }
        }
        for (key, val) in [("level", level), ("kind", kind)] {
            let val = read(&mut env, &val)?;
            if !val.is_empty() { query.insert(key.into(), json!(val)); }
        }
        let query = Value::Object(query).to_string();
        output(|buffer, cap, required| unsafe { meowz_history_read_events(input(&home), input(&query), buffer, cap, required) })
    })();
    string(&env, result.unwrap_or_else(error))
} }

fn traffic_query(
    env: &mut JNIEnv,
    from: JString,
    to: JString,
    by: JString,
    filters: [JString; 4],
) -> anyhow::Result<Value> {
    let mut query =
        json!({"from": read(env, &from)?, "to": read(env, &to)?, "by": read(env, &by)?});
    for (key, val) in ["host", "app", "policy", "interface"]
        .into_iter()
        .zip(filters)
    {
        let val = read(env, &val)?;
        if !val.is_empty() {
            query[key] = json!(val);
        }
    }
    Ok(query)
}

core_jni! { fn nativeReadTraffic(mut env: JNIEnv, _class: JClass, home: JString, from: JString,
    to: JString, by: JString, host: JString, app: JString, policy: JString, interface: JString) -> jstring {
    let result = (|| -> anyhow::Result<String> {
        let home = read(&mut env, &home)?;
        let query = traffic_query(&mut env, from, to, by, [host, app, policy, interface])?.to_string();
        output(|buffer, cap, required| unsafe { meowz_history_read_traffic(input(&home), input(&query), buffer, cap, required) })
    })();
    string(&env, result.unwrap_or_else(error))
} }

fn traffic_page(
    mut query: Value,
    sort: &str,
    order: &str,
    limit: jint,
    offset: jint,
    call: impl Fn(&str, *mut c_char, usize, *mut usize) -> meowz_status,
) -> anyhow::Result<String> {
    // Bad Android arguments must not masquerade as a legacy core.
    anyhow::ensure!(
        matches!(sort, "bytes" | "requests" | "name" | "lastSeen")
            && matches!(order, "asc" | "desc")
            && limit >= 0
            && offset >= 0,
        "Invalid ledger page"
    );
    let legacy = query.to_string();
    query["sort"] = json!(sort);
    query["order"] = json!(order);
    query["offset"] = json!(offset);
    if limit > 0 {
        query["limit"] = json!(limit);
    }
    let page = query.to_string();
    // Older LedgerQuery has deny_unknown_fields. Only that status may switch
    // formats. Keep the selected format when output() grows its buffer.
    let use_legacy = Cell::new(false);
    output(|buffer, cap, required| {
        if !use_legacy.get() {
            let status = call(&page, buffer, cap, required);
            if status != INVALID {
                return status;
            }
            use_legacy.set(true);
        }
        call(&legacy, buffer, cap, required)
    })
}

core_jni! { fn nativeReadTrafficPage(mut env: JNIEnv, _class: JClass, home: JString, from: JString,
    to: JString, by: JString, host: JString, app: JString, policy: JString, interface: JString,
    sort: JString, order: JString, limit: jint, offset: jint) -> jstring {
    let result = (|| -> anyhow::Result<String> {
        let home = read(&mut env, &home)?;
        let query = traffic_query(&mut env, from, to, by, [host, app, policy, interface])?;
        let sort = read(&mut env, &sort)?;
        let order = read(&mut env, &order)?;
        traffic_page(query, &sort, &order, limit, offset, |query, buffer, cap, required| unsafe {
            meowz_history_read_traffic(input(&home), input(query), buffer, cap, required)
        })
    })();
    string(&env, result.unwrap_or_else(error))
} }

core_jni! { fn nativeClearTraffic(mut env: JNIEnv, _class: JClass, home: JString) -> jboolean {
    let Ok(home) = read(&mut env, &home) else { return JNI_FALSE; };
    let slot = RUN.lock();
    if let Some(run) = slot.as_ref().filter(|run| run.ready() && run.data_dir == home) {
        return jboolean::from(run.controller("DELETE", "/traffic/ledger").is_ok());
    }
    jboolean::from(unsafe { meowz_history_clear_traffic(input(&home)) } == OK)
} }

core_jni! { fn nativeSetTimeZone(_env: JNIEnv, _class: JClass, offset: jint, next: jlong, next_offset: jint) {
    let slot = RUN.lock();
    {
        let mut context = TRAFFIC.lock();
        context.offset = offset;
        context.next = next;
        context.next_offset = next_offset;
    }
    if let Some(run) = slot.as_ref() { apply_context(run); }
} }

core_jni! { fn nativeSetTrafficInterface(mut env: JNIEnv, _class: JClass, label: JString) {
    let Ok(label) = read(&mut env, &label) else { return; };
    let slot = RUN.lock();
    set_label(&label);
    if let Some(run) = slot.as_ref() { apply_context(run); }
} }

core_jni! { fn nativeRecordNetworkChange(mut env: JNIEnv, _class: JClass, warning: jboolean, message: JString, fields: JString) {
    let (Ok(message), Ok(fields)) = (read(&mut env, &message), read(&mut env, &fields)) else { return; };
    let slot = RUN.lock();
    if let Some(run) = slot.as_ref().filter(|run| run.ready()) {
        unsafe { meowz_engine_record_network_change(run.engine, run.network_generation,
            u32::from(warning != JNI_FALSE), input(&message), input(&fields)) };
    }
} }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn traffic_page_passes_sort_and_numeric_limits_without_changing_filters() {
        let base = json!({"from": "2026-12-01", "to": "2026-12-10", "by": "host", "app": "Å"});
        for limit in [0, 24] {
            let mut expected = base.clone();
            expected["sort"] = json!("lastSeen");
            expected["order"] = json!("asc");
            expected["offset"] = json!(48);
            if limit > 0 {
                expected["limit"] = json!(limit);
            }
            traffic_page(
                base.clone(),
                "lastSeen",
                "asc",
                limit,
                48,
                |raw, _, _, _| {
                    assert_eq!(serde_json::from_str::<Value>(raw).unwrap(), expected);
                    OK
                },
            )
            .unwrap();
        }
    }

    #[test]
    fn legacy_traffic_fallback_preserves_filters_and_sticks_across_resize() {
        let base = json!({"by": "app", "host": "example.test", "interface": "Wi-Fi"});
        let calls = Cell::new(0);
        traffic_page(
            base.clone(),
            "name",
            "desc",
            25,
            50,
            |raw, _, cap, required| {
                let n = calls.get();
                calls.set(n + 1);
                let sent = serde_json::from_str::<Value>(raw).unwrap();
                if n == 0 {
                    assert_eq!(sent["offset"], 50);
                    return INVALID;
                }
                assert_eq!(sent, base);
                if n == 1 {
                    // output() provides writable storage for the required byte count.
                    unsafe { *required = cap + 1 };
                    return BUFFER_TOO_SMALL;
                }
                OK
            },
        )
        .unwrap();
        assert_eq!(calls.get(), 3);
    }

    #[test]
    fn traffic_errors_never_repeat_non_invalid_requests() {
        for failure in [TIMEOUT, EXPIRED, INVALID] {
            let calls = Cell::new(0);
            let result = traffic_page(json!({}), "bytes", "desc", 5, 0, |_, _, _, _| {
                calls.set(calls.get() + 1);
                failure
            });
            assert!(result.is_err());
            assert_eq!(calls.get(), if failure == INVALID { 2 } else { 1 });
        }
        for (limit, offset) in [(-1, 0), (1, -1)] {
            assert!(
                traffic_page(json!({}), "bytes", "desc", limit, offset, |_, _, _, _| {
                    panic!("negative page argument reached the core")
                })
                .is_err()
            );
        }
    }
}
