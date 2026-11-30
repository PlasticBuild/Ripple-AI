//! Per-engine request ownership shared by asynchronous inference, GPU kernels,
//! and compressed attention. A cache or layer has no authority outside a lease.

use std::{sync::{Arc, Mutex}, time::Instant};
use crate::{CancelHandle, EngineFailure, FailureKind, RequestContext};

#[derive(Clone)]
pub struct RequestExecution {
    pub id: u64,
    pub cancellation: CancelHandle,
    pub deadline: Instant,
}
impl RequestExecution {
    pub fn check(&self) -> Result<(), EngineFailure> {
        RequestContext { request_id: self.id, cancellation: self.cancellation.clone(),
            deadline: self.deadline }.check()
    }
}

/// Shared only by one loaded engine. There is no process-global or thread-local
/// request state, so a scheduler thread cannot accidentally borrow another chat.
#[derive(Default)]
pub struct RequestExecutionSlot(Mutex<Option<RequestExecution>>);
impl RequestExecutionSlot {
    pub fn install(self: &Arc<Self>, context: &RequestContext) -> Result<ExecutionLease, EngineFailure> {
        context.check()?;
        if context.request_id == 0 { return Err(EngineFailure::validation("zero execution request ID")); }
        let mut slot = self.0.lock().map_err(|_| retirement("execution slot poisoned"))?;
        if slot.is_some() { return Err(retirement("execution slot is already owned")); }
        *slot = Some(RequestExecution { id: context.request_id,
            cancellation: context.cancellation.clone(), deadline: context.deadline });
        Ok(ExecutionLease { slot: self.clone(), id: context.request_id, retired: false })
    }

    pub fn current(&self) -> Result<RequestExecution, EngineFailure> {
        self.0.lock().map_err(|_| retirement("execution slot poisoned"))?
            .clone().ok_or_else(|| retirement("execution requires an active request lease"))
    }

    /// Long-lived model/cache hook. Absent ownership, deadline expiry, cancellation
    /// and poisoned ownership all stop work. It must not be replaced by an
    /// independent flag that the actual Android request cannot revoke.
    pub fn stop_probe(self: &Arc<Self>) -> Arc<dyn Fn() -> bool + Send + Sync> {
        let slot = self.clone();
        Arc::new(move || slot.current().and_then(|request| request.check()).is_err())
    }
}

fn retirement(message: &str) -> EngineFailure {
    EngineFailure::described(FailureKind::Retirement, message)
}

/// Retire only after the native scheduler has acknowledged reset or shutdown.
/// Dropping an unjoined lease revokes its cancellation and leaves the slot
/// occupied, preventing a fresh request from reusing uncertain native state.
pub struct ExecutionLease { slot: Arc<RequestExecutionSlot>, id: u64, retired: bool }
impl ExecutionLease {
    pub fn retire(mut self) -> Result<(), EngineFailure> {
        let mut slot = self.slot.0.lock().map_err(|_| retirement("execution slot poisoned"))?;
        if slot.as_ref().map(|request| request.id) != Some(self.id) {
            return Err(retirement("execution lease ownership changed"));
        }
        *slot = None;
        self.retired = true;
        Ok(())
    }
}
impl Drop for ExecutionLease {
    fn drop(&mut self) {
        if !self.retired {
            if let Ok(slot) = self.slot.0.lock() {
                if let Some(request) = slot.as_ref().filter(|request| request.id == self.id) {
                    request.cancellation.cancel();
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;
    fn context(id: u64) -> RequestContext {
        RequestContext { request_id: id, cancellation: CancelHandle::default(),
            deadline: Instant::now() + Duration::from_secs(5) }
    }
    #[test] fn probe_requires_ownership_and_tracks_real_request_cancellation() {
        let slot=Arc::new(RequestExecutionSlot::default());
        let stop=slot.stop_probe();
        assert!(stop());
        let request=context(1); let lease=slot.install(&request).unwrap();
        assert!(!stop()); assert!(slot.install(&context(2)).is_err());
        request.cancellation.cancel(); assert!(stop());
        lease.retire().unwrap(); assert!(stop());
        let next=slot.install(&context(3)).unwrap(); assert!(!stop());
        next.retire().unwrap(); assert!(stop());
    }
    #[test] fn dropped_unjoined_lease_revokes_and_blocks_reuse() {
        let slot=Arc::new(RequestExecutionSlot::default()); let request=context(4);
        drop(slot.install(&request).unwrap());
        assert!(request.cancellation.is_cancelled()); assert!(slot.stop_probe()());
        assert!(slot.install(&context(5)).is_err());
    }
    #[test] fn deadline_is_seen_by_long_lived_cache_probe() {
        let slot=Arc::new(RequestExecutionSlot::default()); let request=context(6);
        let lease=slot.install(&request).unwrap();
        slot.0.lock().unwrap().as_mut().unwrap().deadline=Instant::now()-Duration::from_secs(1);
        assert!(slot.stop_probe()());
        assert_eq!(slot.current().unwrap().check().unwrap_err().kind,FailureKind::Deadline);
        lease.retire().unwrap();
    }
    #[test] fn zero_and_already_cancelled_requests_never_own_the_slot() {
        let slot=Arc::new(RequestExecutionSlot::default());
        assert!(slot.install(&context(0)).is_err());
        let request=context(7); request.cancellation.cancel();
        assert!(slot.install(&request).is_err()); assert!(slot.current().is_err());
    }
    #[test] fn poisoned_ownership_stops_cache_work() {
        let slot=Arc::new(RequestExecutionSlot::default()); let poisoned=slot.clone();
        let _=std::thread::spawn(move || { let _guard=poisoned.0.lock().unwrap(); panic!("public poison fixture"); }).join();
        assert!(slot.stop_probe()()); assert!(slot.install(&context(8)).is_err());
    }
}
