# Build 57 Rust Vulkan compute

This crate owns Rust Q8_0 and Q4_K matrix loading/packing, Vulkan compute through wgpu,
resident quantized weights, memory admission, and cooperative cancellation.
It does not call llama.cpp, C++, a browser, or a rendering surface.

Pinned dependencies: wgpu 30.0.1 (Vulkan/WGSL/std features only), pollster 0.4.0,
and the exact Cargo.lock. Upstream MIT/Apache notices must accompany packaging.
The WGSL shader is authored here and translated to SPIR-V by Rust Naga.

## Actual validation

`Test.ps1 -Target Host -RunGpu` passed on 2026-10-10:

- Four unit tests passed.
- A real NVIDIA GeForce RTX 5090 Laptop GPU was selected, backend Vulkan,
  DiscreteGpu, software=false.
- Twelve repeated matrix products passed against a separate f64 CPU reference.
  Dimensions include irregular row count 65, column sizes 32/64/256/1024, and
  batches 1/3/8. Predeclared tolerance: absError <= 0.0003 + 0.00002*abs(reference).
  Worst observed absolute error: 0.000038146973.
- Pre-submission cancellation and expired deadlines were rejected. Resident
  logical weight bytes returned to zero after each matrix was dropped.

These are kernel correctness tests. There is no full-model speed, Android-runtime,
phone-GPU, battery, thermal, submitted-cancellation, or allocation-residency result yet.
`resident_bytes` accounts admitted logical buffers; driver allocation overhead is
separate. CPU scratch packing and model memory are not represented by that count.

Earlier failed compilation/host tests are preserved. The mapped-range API needed
Result handling. GNU ld produced a binary that faulted in an import-name section;
switching to bundled Rust LLD made the same tests run. No system compiler, PATH,
registry, or driver change was made. Process environment is restored by Test.ps1.

## Q4_K extension validation

The Q4_K extension passed `Test.ps1 -Target Host -RunGpu` on 2026-10-10:
nine unit tests, all 12 retained Q8 products, 13 Q4_K products, and two submitted
cancellation/retirement cases on the physical NVIDIA GPU described above. The
worst absolute error across the numerical products was 0.000038146973, and logical
resident weight bytes returned to zero. The cancellation-probe and final CPU
reference cancellation fixtures passed. The success products also execute the
final GPU readback checks; cancellation/deadline precisely between readback and
return does not yet have a deterministic fixture.

`Test.ps1 -Target Android` then passed: the Vulkan validation example linked for
x86_64-linux-android API 29. This is cross compilation, not Android GPU execution.
Earlier logs are preserved under `q4k-patches/prior-validation`; current logs and
environment-restoration receipts are in the crate directory.

`Q4KMatrix::new(rows, cols, raw_blocks)` accepts the original 144-byte GGUF blocks
for 256 values: little-endian fp16 d/dmin, 12 packed scale/minimum bytes, and 128
packed nibble bytes. Columns must be a multiple of 256. Nonfinite half scales,
shape overflow, and malformed byte lengths are rejected. The matrix keeps raw
bytes and `upload_q4k` uploads exactly those bytes; the shader decodes each weight
as it multiplies, without a resident F32 weight matrix. Existing Q8 API remains.

The independent reference decodes half values and accumulates scalar products in
f64. Known-value unit fixtures isolate all 256 nibble positions and both packed
scale high-bit fields, fp16 subnormals/signs, row/block/batch boundaries, malformed
input, and cancellation after the final block. The hardware example retains all
12 Q8 products and adds 13 Q4_K products, including irregular row tails, multiple
blocks, batches, and one-hot scale-group/final-column probes. The same predeclared
tolerance applies: absError <= 0.0003 + 0.00002*abs(reference).

Two additional hardware cases cancel after queue submission through the shared
probe and require device retirement with no output or retry, one per format.
Pre-submit cancellation/deadline and exact logical resident-byte release remain
checked. The probe fixture relies on the documented fourth cancellation check
being post-submit; a pre-submit rejection fails its retirement assertion.

## Execution and ownership

`VulkanDevice::open(bytes, false)` rejects software/CPU and non-Vulkan adapters.
The memory allowance is supplied by the application; it is not discovered free RAM.
`upload` retains packed Q8 weights (36 bytes/block, including f32 scale).
`upload_q4k` retains raw Q4_K weights (144 bytes/block, including fp16 scales).
`mul` takes batch-major f32 input, cancellation, and an absolute monotonic deadline.
Operations are serialized. Shape overflow, nonfinite values, device mismatches,
binding limits, dispatch limits, and admission limits return explicit errors.

After cancellation/deadline/device failure following submission, the device is
retired and subsequent operations refuse it. No silent CPU/online retry occurs.
The application must run inference in an owned worker process for hard retirement;
an in-process polling deadline cannot guarantee recovery from a stuck driver call
or a system GPU hang. Initialization has the same worker-process requirement.

The current kernel is a foundation: it reads activations back after each operation.
Production inference needs prepared per-layer handles and measurement of transfer/
dispatch costs, followed by resident graph execution where warranted.
These isolated-crate results do not validate full-model Vulkan execution or APK
integration.

Primary API source: https://wgpu.rs/doc/wgpu/enum.Backend.html
