// SPDX-License-Identifier: GPL-3.0-or-later
//! Checked borrowed UTF-16 boundary. Exactly one transient session per process.
use ripple_scenarios::{Config, Error, Session, SYSTEM, MAX_QUESTION_BYTES, MAX_SOURCE_BYTES, MAX_REPLY_BYTES, MAX_REPORT_UNITS};
use std::sync::Mutex;

struct Registry { next: i64, current: Option<(i64, Session)> }
static REGISTRY: Mutex<Registry> = Mutex::new(Registry { next: 1, current: None });
fn error(e: Error) -> i32 { match e { Error::InvalidInput => -1, Error::Limit => -2, Error::Sequence => -5, Error::Finished => -6 } }

/// Caller owns readable, immutable, aligned UTF-16 for the synchronous call.
unsafe fn borrow(data: *const u16, len: usize, max: usize) -> Result<String, i32> {
    if data.is_null() || !data.is_aligned() || len > max { return Err(-1); }
    // SAFETY: the JNI caller holds GetStringChars until this call returns.
    String::from_utf16(unsafe { std::slice::from_raw_parts(data, len) }).map_err(|_| -1)
}

#[unsafe(no_mangle)]
pub extern "C" fn ripple_scenario_abi_v1() -> i32 { 1 }

/// # Safety
/// Both pointers obey `borrow`'s live UTF-16 contract; no borrow is retained.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_scenario_open_v1(q: *const u16, qlen: usize, seed: *const u16, slen: usize, agents: i32, rounds: i32, context: i32) -> i64 {
    // Bound integer configuration before allocation and cast.
    if !(2..=3).contains(&agents) || !(1..=2).contains(&rounds) || !(2048..=32768).contains(&context) { return -2; }
    let mut registry = match REGISTRY.lock() { Ok(v) => v, Err(_) => return -7 };
    if registry.current.is_some() { return -3; }
    // SAFETY: forwarded unchanged from JNI's checked string owners.
    let question = match unsafe { borrow(q, qlen, MAX_QUESTION_BYTES) } { Ok(v) => v, Err(e) => return e as i64 };
    // SAFETY: same synchronous checked borrow.
    let source = match unsafe { borrow(seed, slen, MAX_SOURCE_BYTES) } { Ok(v) => v, Err(e) => return e as i64 };
    let session = match Session::new(&question, &source, Config {agents: agents as usize, rounds: rounds as usize, context_tokens: context as usize}) {
        Ok(v) => v, Err(e) => return error(e) as i64,
    };
    let id = registry.next;
    registry.next = match id.checked_add(1) { Some(v) => v, None => return -2 };
    registry.current = Some((id, session)); id
}

#[unsafe(no_mangle)]
pub extern "C" fn ripple_scenario_query_v1(id: i64, field: i32) -> i32 {
    let registry = match REGISTRY.lock() { Ok(v) => v, Err(_) => return -7 };
    let session = match &registry.current { Some((key, s)) if *key == id && id > 0 => s, _ => return -4 };
    match field {
        1 => session.sequence() as i32,
        2 => session.calls() as i32,
        3 => match session.prompt() { Ok(p) => p.output_tokens as i32, Err(e) => error(e) },
        4 => session.finished() as i32,
        _ => -1,
    }
}

/// # Safety
/// `out` owns `capacity` writable aligned u16 units, never overlapping any input.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_scenario_read_v1(id: i64, kind: i32, out: *mut u16, capacity: usize) -> i32 {
    if out.is_null() || !out.is_aligned() || capacity > MAX_REPORT_UNITS { return -1; }
    let registry = match REGISTRY.lock() { Ok(v) => v, Err(_) => return -7 };
    let session = match &registry.current { Some((key, s)) if *key == id && id > 0 => s, _ => return -4 };
    let value = match kind {
        1 => match session.prompt() { Ok(p) => p.text, Err(e) => return error(e) },
        2 => match session.report() { Ok(v) => v, Err(e) => return error(e) },
        3 => SYSTEM.to_owned(),
        _ => return -1,
    };
    let units: Vec<u16> = value.encode_utf16().collect();
    if units.len() > capacity { return -8; }
    // SAFETY: caller owns the checked output buffer; the Vec is distinct and live.
    unsafe { std::ptr::copy_nonoverlapping(units.as_ptr(), out, units.len()); }
    units.len() as i32
}

/// # Safety
/// `reply` obeys `borrow`'s UTF-16 contract.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_scenario_accept_v1(id: i64, sequence: i32, reply: *const u16, len: usize) -> i32 {
    if sequence <= 0 { return -5; }
    let mut registry = match REGISTRY.lock() { Ok(v) => v, Err(_) => return -7 };
    let session = match &mut registry.current { Some((key, s)) if *key == id && id > 0 => s, _ => return -4 };
    // SAFETY: forwarded unchanged from the checked JNI owner.
    let text = match unsafe { borrow(reply, len, MAX_REPLY_BYTES) } { Ok(v) => v, Err(e) => return e };
    match session.accept(sequence as usize, &text) { Ok(()) => 1, Err(e) => error(e) }
}

#[unsafe(no_mangle)]
pub extern "C" fn ripple_scenario_close_v1(id: i64) -> i32 {
    let mut registry = match REGISTRY.lock() { Ok(v) => v, Err(_) => return -7 };
    if !registry.current.as_ref().is_some_and(|(key, _)| *key == id && id > 0) { return -4; }
    registry.current = None; 1
}


#[cfg(test)]
mod tests {
    use super::*;
    static TEST_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn boundary_rejects_bad_utf16_and_configuration_without_claiming_session() {
        let _guard=TEST_LOCK.lock().unwrap();
        let empty=[0u16;1]; let valid="What if?".encode_utf16().collect::<Vec<_>>();
        let bad=[0xd800u16];
        // SAFETY: all supplied arrays are live/aligned; null is intentionally rejected before borrow.
        unsafe {
            assert_eq!(ripple_scenario_open_v1(std::ptr::null(),0,empty.as_ptr(),0,2,1,4096),-1);
            assert_eq!(ripple_scenario_open_v1(bad.as_ptr(),1,empty.as_ptr(),0,2,1,4096),-1);
            assert_eq!(ripple_scenario_open_v1(valid.as_ptr(),valid.len(),empty.as_ptr(),0,1,1,4096),-2);
            let id=ripple_scenario_open_v1(valid.as_ptr(),valid.len(),empty.as_ptr(),0,2,1,4096);
            assert!(id>0); assert_eq!(ripple_scenario_close_v1(id),1);
        }
    }

    #[test]
    fn second_admission_and_stale_handles_cannot_change_current_owner() {
        let _guard=TEST_LOCK.lock().unwrap();
        let q="What if?".encode_utf16().collect::<Vec<_>>(); let empty=[0u16;1];
        let reply="A possible outcome.".encode_utf16().collect::<Vec<_>>();
        // SAFETY: live aligned independent inputs/output remain owned for each synchronous call.
        unsafe {
            let id=ripple_scenario_open_v1(q.as_ptr(),q.len(),empty.as_ptr(),0,2,1,4096);
            assert!(id>0);
            assert_eq!(ripple_scenario_open_v1(q.as_ptr(),q.len(),empty.as_ptr(),0,2,1,4096),-3);
            assert_eq!(ripple_scenario_close_v1(id+1),-4);
            assert_eq!(ripple_scenario_query_v1(id,1),1);
            assert_eq!(ripple_scenario_query_v1(id,99),-1);
            assert_eq!(ripple_scenario_accept_v1(id,2,reply.as_ptr(),reply.len()),-5);
            assert_eq!(ripple_scenario_query_v1(id,1),1);
            let mut tiny=[0u16;1];
            assert_eq!(ripple_scenario_read_v1(id,1,tiny.as_mut_ptr(),tiny.len()),-8);
            for seq in 1..=3 {assert_eq!(ripple_scenario_accept_v1(id,seq,reply.as_ptr(),reply.len()),1);}
            assert_eq!(ripple_scenario_query_v1(id,4),1);
            let mut report=vec![0u16;MAX_REPORT_UNITS];
            assert!(ripple_scenario_read_v1(id,2,report.as_mut_ptr(),report.len())>0);
            assert_eq!(ripple_scenario_close_v1(id),1);
            assert_eq!(ripple_scenario_query_v1(id,1),-4);
            let next=ripple_scenario_open_v1(q.as_ptr(),q.len(),empty.as_ptr(),0,2,1,4096);
            assert!(next>id);
            assert_eq!(ripple_scenario_close_v1(id),-4);
            assert_eq!(ripple_scenario_query_v1(next,1),1);
            assert_eq!(ripple_scenario_close_v1(next),1);
        }
    }
}
