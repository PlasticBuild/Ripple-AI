use ripple_geniex::{LoadConfig, Runtime, Sampling};
use std::path::Path;
use std::time::Instant;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() != 5 || args[1] != "--pack" || args[3] != "--model" {
        eprintln!("usage: npu_probe --pack VERIFIED_CANONICAL_PACK --model VERIFIED_CANONICAL_Q4_0");
        std::process::exit(2);
    }
    let start = Instant::now();
    let result = (|| {
        let runtime = Runtime::initialize(Path::new(&args[2]))?;
        let session = runtime.load(1, Path::new(&args[4]), LoadConfig {
            context: 2048, threads: 4, batch_threads: 4, batch: 512, micro_batch: 128,
        })?;
        let loaded_ms = start.elapsed().as_millis();
        let answer = runtime.generate(session, 2,
            &[("user".into(), "How do you eat an apple?".into())], false,
            Sampling { max_tokens: 128, temperature: 0.7, top_p: 0.8, top_k: 20,
                min_p: 0.05, repetition_penalty: 1.0, seed: 42 }, &mut |_| true);
        let close = runtime.close(session);
        let output = answer?;
        close?;
        // Text is deliberately omitted. This is a public synthetic numeric probe.
        println!("{{\"requested\":\"npu\",\"selected\":\"HTP0\",\"operatorExecutionProven\":false,\"joined\":true,\"loadElapsedMs\":{},\"totalElapsedMs\":{},\"promptTokens\":{},\"outputTokens\":{},\"ttftUs\":{},\"promptUs\":{},\"decodeUs\":{},\"answerChars\":{}}}",
            loaded_ms, start.elapsed().as_millis(), output.prompt_tokens, output.output_tokens,
            output.ttft_us, output.prompt_us, output.decode_us, output.text.chars().count());
        Ok::<(), ripple_geniex::policy::Error>(())
    })();
    if let Err(error) = result {
        eprintln!("GENIEX_{error:?}");
        std::process::exit(1);
    }
}
