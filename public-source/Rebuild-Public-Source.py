"""Audit or assemble this exported Build 60 source; no upload or device access.

--check-only is read-only. --build --execute uses an explicit JDK/SDK and fresh
external output. Without signing materials it assembles an unsigned release.
The source ZIP does not bundle toolchains, registry caches or optional models.
"""
from __future__ import annotations
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import zipfile

sys.dont_write_bytecode = True

def need(ok, message):
    if not ok: raise ValueError(message)

def regular(path, directory=False):
    for p in (path, *path.parents):
        s = p.lstat()
        need(not stat.S_ISLNK(s.st_mode) and not getattr(s, "st_file_attributes", 0) & 0x400, "Link/reparse path refused")
    s = path.stat()
    need(stat.S_ISDIR(s.st_mode) if directory else stat.S_ISREG(s.st_mode), "Regular input required")
    return s

def safe(name):
    need(isinstance(name, str) and name and not PurePosixPath(name).is_absolute()
         and "\\" not in name and ":" not in name and all(x not in ("", ".", "..") for x in name.split("/")),
         "Unsafe source member")
    return name

def pin(path):
    before = regular(path)
    with path.open("rb") as f: sha = hashlib.file_digest(f, "sha256").hexdigest()
    after = regular(path)
    need((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns), "Input changed during hash")
    return {"bytes": before.st_size, "sha256": sha}

def save(path, value):
    with path.open("x", encoding="utf-8", newline="\n") as f:
        json.dump(value, f, indent=2); f.write("\n")

def source_audit(root, manifest):
    regular(root, True)
    seen = set()
    for row in manifest["files"]:
        need(set(row) == {"path", "bytes", "sha256"}, "Closed public source row required")
        name = safe(row["path"])
        need(name.casefold() not in seen, "Duplicate/case-colliding manifest member")
        seen.add(name.casefold())
        need(pin(root / name) == {k: row[k] for k in ("bytes", "sha256")}, "Public source member differs: " + name)
    # Reject added source files, including private records or unpinned app code.
    # Only known generated build/cache directory names are ignored after assembly.
    generated = {".gradle", ".kotlin", ".git", ".idea", "__pycache__", "target", "provider-target",
                 "cargo-home", "provider-cargo-home", ".cxx", ".externalnativebuild"}
    expected = seen | {"public-source-manifest.json"}
    actual = set()
    for directory, dirs, files in os.walk(root, followlinks=False):
        parent = Path(directory)
        regular(parent, True)
        for name in list(dirs):
            regular(parent / name, True)
            rel = (parent / name).relative_to(root).as_posix()
            if name.casefold() in generated or (name.casefold() == "build" and rel != "build" and not rel.startswith("rust/build57-engine/upstream/")):
                dirs.remove(name)
        for name in files:
            rel = (parent / name).relative_to(root).as_posix()
            safe(rel); regular(parent / name)
            need(rel.casefold() not in actual, "Case-colliding source tree")
            actual.add(rel.casefold())
    need(actual == expected, "Unmanifested/missing source member found")
    # Prove relative native proof rows remain an exact input closure. No test
    # result/runtime flag is created or upgraded by this audit.
    for name in manifest["proofInputRebinds"]:
        proof = json.loads((root / safe(name)).read_text(encoding="utf-8"))
        def visit(value):
            if isinstance(value, dict):
                relative = value.get("path")
                if isinstance(relative, str) and {"bytes", "sha256"} <= set(value) and not relative.startswith(("SOURCE_ROOT/", "HISTORICAL_EVIDENCE/")):
                    safe(relative)
                    need(pin(root / relative) == {k: value[k] for k in ("bytes", "sha256")}, "Native proof input differs: " + relative)
                for x in value.values(): visit(x)
            elif isinstance(value, list):
                for x in value: visit(x)
        visit(proof)
    return []

def compare_apks(reference, rebuilt):
    def members(path):
        with zipfile.ZipFile(path) as z:
            need(len(z.namelist()) == len(set(z.namelist())), "Duplicate APK member")
            result = {}
            for info in z.infolist():
                n = info.filename
                # Only signing envelope entries are excluded. Dependency notices,
                # services, resources, DEX, manifest and all other entries compare.
                if n == "META-INF/MANIFEST.MF" or (n.startswith("META-INF/") and n.endswith((".RSA", ".DSA", ".EC", ".SF"))): continue
                with z.open(info) as f: result[n] = {"bytes": info.file_size, "sha256": hashlib.file_digest(f, "sha256").hexdigest()}
            return result
    expected, actual = members(reference), members(rebuilt)
    return {"allNonSignatureMembersEqual": expected == actual,
            "referenceMembers": len(expected), "rebuiltMembers": len(actual),
            "missing": sorted(expected.keys() - actual.keys()), "extra": sorted(actual.keys() - expected.keys()),
            "different": sorted(k for k in expected.keys() & actual.keys() if expected[k] != actual[k])}

def main():
    p = argparse.ArgumentParser(description=__doc__)
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check-only", action="store_true")
    mode.add_argument("--build", action="store_true")
    p.add_argument("--execute", action="store_true")
    p.add_argument("--java-home", type=Path)
    p.add_argument("--android-sdk", type=Path)
    p.add_argument("--gradle-user-home", type=Path, help="Optional existing external dependency cache; toolchain/cache contents are not bundled")
    p.add_argument("--output", type=Path)
    p.add_argument("--reference-apk", type=Path)
    args = p.parse_args()
    root = Path(__file__).resolve().parents[1]
    regular(root / "PUBLIC-SOURCE-MANIFEST.json")
    manifest = json.loads((root / "PUBLIC-SOURCE-MANIFEST.json").read_text(encoding="utf-8"))
    need(manifest["schema"] == 1 and manifest["build"] == 60 and manifest["versionCode"] == 137
         and manifest["publicSourceApproved"] is True and manifest["sourcePackagingIsRebuildProof"] is False,
         "Exact reviewed public Build60/vc137 export marker required")
    source_audit(root, manifest)
    if args.check_only:
        print(json.dumps({"sourceMemberPinsPassed": True,
                          "buildExecuted": False, "apkEqualityProven": False}))
        return
    need(args.execute and args.java_home and args.android_sdk and args.output and args.reference_apk,
         "Build requires --execute, explicit JDK/SDK, fresh external output and exact reference APK")
    output = Path(os.path.abspath(args.output))
    need(not output.is_relative_to(root) and not root.is_relative_to(output) and not os.path.lexists(output),
         "Fresh external build output required")
    regular(output.parent, True)
    regular(args.java_home, True); regular(args.android_sdk, True)
    java = args.java_home / "bin" / ("java.exe" if os.name == "nt" else "java")
    regular(java)
    need(pin(args.reference_apk)["sha256"] == manifest["apkSha256"], "Exact signed reference APK required")
    source_audit(root, manifest)
    output.mkdir()
    init = output / "external-build.init.gradle"
    init.write_text('gradle.beforeProject { p -> p.layout.buildDirectory.set(new File(p.providers.gradleProperty("publicRebuildOutput").get(), p.path.replace(":", "_") ?: "root")) }\n', encoding="utf-8")
    env = os.environ.copy()
    for name in ("CIRCLE_KEYSTORE_FILE", "CIRCLE_KEYSTORE_PASSWORD", "CIRCLE_KEY_ALIAS"):
        env.pop(name, None)
    cache = Path(os.path.abspath(args.gradle_user_home)) if args.gradle_user_home else output / "gradle-home"
    need(not cache.is_relative_to(root), "Dependency cache must remain outside exported source")
    if os.path.lexists(cache): regular(cache, True)
    env.update(JAVA_HOME=str(args.java_home), ANDROID_HOME=str(args.android_sdk), ANDROID_SDK_ROOT=str(args.android_sdk), GRADLE_USER_HOME=str(cache))
    argv = [str(java), "-classpath", str(root / "gradle/wrapper/gradle-wrapper.jar"),
            "org.gradle.wrapper.GradleWrapperMain", "-p", str(root), "-I", str(init),
            "-PpublicRebuildOutput=" + str(output / "build"), "--console=plain", "--no-daemon", "--max-workers=2",
            "-Dorg.gradle.jvmargs=-Xmx6g -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=4",
            "-Pkotlin.compiler.execution.strategy=in-process", "-PcoreTestBuild=false", "-PrippleLiteRtProbe=false",
            ":app:testDebugUnitTest", ":app:assembleRelease", ":app:lintRelease"]
    save(output / "arguments.json", argv)
    code = 1
    try:
        with (output / "build.log").open("xb") as log:
            # No process-global sleep, signing access, uploads or device commands.
            process = subprocess.Popen(argv, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
            try:
                code = process.wait(timeout=1800)
            except subprocess.TimeoutExpired:
                if os.name == "nt":
                    subprocess.run(["taskkill.exe", "/PID", str(process.pid), "/T", "/F"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20)
                else:
                    process.kill()
                process.wait(timeout=20)
                raise
        source_audit(root, manifest)
        built = list((output / "build/_app/outputs/apk/release").glob("*.apk"))
        need(code == 0 and len(built) == 1, "Public-source release assembly failed or APK scope differs")
        import xml.etree.ElementTree as ET
        reports = list((output / "build/_app/test-results/testDebugUnitTest").glob("TEST-*.xml"))
        totals = {k: 0 for k in ("tests", "failures", "errors", "skipped")}
        for report in reports:
            for key in totals: totals[key] += int(ET.parse(report).getroot().attrib.get(key, 0))
        need(totals["tests"] > 0 and all(totals[k] == 0 for k in ("failures", "errors", "skipped")), "Full public-source JVM run must pass without skips")
        equality = compare_apks(args.reference_apk, built[0])
        save(output / "result.json", {"exitCode": code, "coreTestBuild": False, "unitTotals": totals,
            "sourceMemberPinsAfterPassed": True, "unsignedRebuiltAPK": pin(built[0]), "referenceAPK": pin(args.reference_apk),
            "comparison": equality, "signerEqualityExpected": False, "deviceQualified": False})
        need(equality["allNonSignatureMembersEqual"], "Build passed but packaged members differ; inspect result.json, do not claim equality")
        print(json.dumps({"buildExecuted": True, "unitTotals": totals, "allNonSignatureMembersEqual": True,
                          "deviceQualified": False}))
    except BaseException as error:
        save(output / "FAILED.json", {"exitCode": code, "errorType": type(error).__name__,
                                      "message": str(error), "deviceQualified": False})
        raise

if __name__ == "__main__": main()
