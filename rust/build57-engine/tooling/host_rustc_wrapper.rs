use std::{env, ffi::OsString, process::{Command, exit}};

fn main() {
    let mut arguments = env::args_os().skip(1);
    let compiler = arguments.next().expect("Cargo must supply rustc path");
    let mut arguments: Vec<OsString> = arguments.collect();
    let target = arguments.windows(2).find(|pair| pair[0] == "--target")
        .map(|pair| pair[1].to_string_lossy().into_owned());
    let host_crate = arguments.iter().any(|arg| arg == "--crate-name")
        && target.as_deref().is_none_or(|target| target == "x86_64-pc-windows-gnu");
    if host_crate {
        let linker = env::var("RIPPLE_HOST_RUSTC_LINKER").expect("isolated host linker required");
        let dlltool = env::var("RIPPLE_HOST_DLLTOOL").expect("isolated host dlltool required");
        for option in [format!("linker={linker}"), "linker-flavor=ld.lld".into(),
            "link-self-contained=yes".into(), format!("dlltool={dlltool}")] {
            arguments.push("-C".into());
            arguments.push(option.into());
        }
    }
    let result = Command::new(compiler).args(arguments).status()
        .expect("failed to start pinned compiler");
    exit(result.code().unwrap_or(1));
}
