#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error {
    Unsupported, Pack, Device, Version, Busy, Stale, Cancelled, Input,
    Context, Native(i32), Poisoned, Callback,
}
pub type Result<T> = std::result::Result<T, Error>;

pub fn strict_device(ids: &[String], resolved: &str, layers: i32, warning: bool) -> Result<()> {
    if warning || resolved != "HTP0" || layers != -1 || !ids.iter().any(|id| id == "HTP0") {
        return Err(Error::Device);
    }
    Ok(())
}

pub fn prompt_fits(utf8_bytes: usize, max_tokens: usize, context: usize) -> bool {
    utf8_bytes.checked_add(max_tokens).and_then(|n| n.checked_add(2))
        .is_some_and(|upper| upper <= context)
}

pub fn valid_stop(s: &str) -> bool {
    matches!(s, "eos" | "length" | "user" | "stop_sequence" | "context_length")
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_exact_present_htp_without_coercion_is_admitted() {
        let htp = vec!["CPU".into(), "HTP0".into()];
        assert_eq!(strict_device(&htp, "HTP0", -1, false), Ok(()));
        for (ids, name, layers, warning) in [
            (vec!["CPU".into()], "HTP0", -1, false),
            (htp.clone(), "CPU", -1, false),
            (htp.clone(), "", -1, false),
            (htp.clone(), "HTP0", 0, false),
            (htp, "HTP0", -1, true),
        ] { assert_eq!(strict_device(&ids, name, layers, warning), Err(Error::Device)); }
    }
    #[test]
    fn no_context_overflow_or_implicit_history_shift() {
        assert!(prompt_fits(1918, 128, 2048));
        assert!(!prompt_fits(1919, 128, 2048));
        assert!(!prompt_fits(usize::MAX, 1, 2048));
        assert!(!prompt_fits(1, usize::MAX, 2048));
    }
    #[test]
    fn closed_stop_reasons_only() {
        assert!(valid_stop("eos"));
        assert!(valid_stop("user"));
        assert!(!valid_stop("CPU fallback at private/path"));
    }
}
