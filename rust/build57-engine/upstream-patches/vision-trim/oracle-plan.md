# LFM vision common patch trim oracle

The frozen CPU release baseline uses `vision.before.rs`. The implementation change is limited to the shared crop sequence length inside `VisionModel::forward`; preprocessing, crop order, original spatial shapes, valid patch positions, token expansion, and projection stay unchanged.

Before executing any parity tests, the F32 acceptance bound is fixed to `abs(actual-reference) <= 2e-4 + 2e-4*abs(reference)` for every valid output coordinate. Both outputs must be finite. The comparison uses one deterministic model with nonzero patch/position/attention/MLP/norm weights and biases. The baseline oracle explicitly executes the original embedding, full padded mask, encoder, and post-norm path. It does not call the new trim function.

Cases cover a single short crop, mixed non-square crops in their original order, an actual 256/1024 sequence ratio, and a batch containing a full 1024-patch crop. Padded pixel values are nonzero and deliberately different from valid pixels. Only valid output rows are compared. Crop lengths, common output length, and the no-trim case are checked exactly. Invalid binary-prefix masks, zero/oversized/malformed spatial shapes, and batch/rank mismatches must reject before encoder execution.

No tests or builds are authorized until the root grants the next heavy slot. Real-model before/after image parity and timings are owned by the root using the preserved baseline release binary. Unit parity alone does not establish real-model performance or end-to-end token parity.
