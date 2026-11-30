"""Preserve the Q4_K source change; this script does not build or execute Rust."""
from pathlib import Path
import datetime
import difflib
import hashlib
import json
import shutil

receipt = Path(__file__).resolve().parent
crate = receipt.parent
files = ["src/lib.rs", "src/gpu.rs", "src/q4k.rs", "src/q4k_matmul.wgsl", "examples/validate.rs", "README.md"]
records = []
diff = []
for name in files:
    current = crate / name
    before = receipt / "before" / name
    after = receipt / "after" / name
    after.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(current, after)
    old = before.read_bytes() if before.exists() else b""
    new = current.read_bytes()
    records.append({"path": name, "beforeSha256": hashlib.sha256(old).hexdigest() if before.exists() else None,
                    "afterSha256": hashlib.sha256(new).hexdigest(), "bytes": len(new)})
    diff.extend(difflib.unified_diff(old.decode().splitlines(keepends=True), new.decode().splitlines(keepends=True),
                fromfile=f"a/{name}" if before.exists() else "/dev/null", tofile=f"b/{name}"))
patch = "".join(diff).replace("\r\n", "\n").encode()
(receipt / "q4k-raw-blocks.patch").write_bytes(patch)
manifest = {"frozenUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "compiled": False, "testsExecuted": False, "deviceExecuted": False,
            "reason": "Source freeze before the root grants the shared compilation and GPU validation slot.",
            "api": ["Q4KMatrix::new(rows, cols, raw_blocks: Vec<u8>)", "Q4KMatrix::{rows, cols, raw_bytes, mul_reference}",
                    "VulkanDevice::upload_q4k(&Q4KMatrix, &Cancellation) -> Result<VulkanMatrix, ComputeError>",
                    "VulkanDevice::mul uses the resident matrix format; the Q8 API is unchanged."],
            "residentQ4KBytesPerBlock": 144, "valuesPerQ4KBlock": 256,
            "limitsUnchanged": True, "providerSourceEdited": False,
            "sourceUnitTests": 9, "hardwareQ8Products": 12, "hardwareQ4KProducts": 13,
            "submittedCancellationCases": 2,
            "numericalTolerance": "absError <= 0.0003 + 0.00002 * abs(reference)",
            "pending": ["Host unit tests", "Host physical Vulkan numerical and submitted-cancel validation",
                        "Android cross compilation", "Later cancellation-probe and terminal-check regression coverage"],
            "patchSha256": hashlib.sha256(patch).hexdigest(), "files": records,
            "cargoLockSha256": hashlib.sha256((crate / "Cargo.lock").read_bytes()).hexdigest()}
(receipt / "source-freeze.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
print(json.dumps({"receipt": str(receipt), "patchSha256": manifest["patchSha256"], "files": len(records),
                  "compiled": False, "testsExecuted": False}))
