# Build 57 Rust Vulkan compute

This crate owns Rust Q8_0 matrix loading/packing, Vulkan compute through wgpu,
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

## Execution and ownership

`VulkanDevice::open(bytes, false)` rejects software/CPU and non-Vulkan adapters.
The memory allowance is supplied by the application; it is not discovered free RAM.
`upload` retains packed Q8 weights (36 bytes/block, including f32 scale).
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
dispatch costs, followed by resident graph execution where warranted. Vulkan is
not yet connected to the app's model path or enabled in the APK.

Primary API source: https://wgpu.rs/doc/wgpu/enum.Backend.html
