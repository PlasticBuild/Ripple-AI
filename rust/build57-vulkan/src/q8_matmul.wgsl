struct Shape { rows: u32, cols: u32, batch: u32, pad: u32 };
@group(0) @binding(0) var<storage,read> weights: array<u32>;
@group(0) @binding(1) var<storage,read> input: array<f32>;
@group(0) @binding(2) var<storage,read_write> output: array<f32>;
@group(0) @binding(3) var<uniform> shape: Shape;

fn signed_byte(word: u32, shift: u32) -> f32 {
    // Arithmetic shift sign-extends, including -128 and -1.
    return f32(bitcast<i32>((word >> shift) << 24u) >> 24);
}

@compute @workgroup_size(64)
fn main(@builtin(global_invocation_id) id: vec3<u32>) {
    let row=id.x;
    let batch=id.y;
    if row>=shape.rows || batch>=shape.batch { return; }
    var acc=vec4<f32>(0.0);
    let blocks=shape.cols/32u;
    for(var block=0u; block<blocks; block=block+1u) {
        let base=(row*blocks+block)*9u;
        let scale=bitcast<f32>(weights[base]);
        for(var j=0u; j<8u; j=j+1u) {
            let word=weights[base+1u+j];
            let x=batch*shape.cols+block*32u+j*4u;
            let q=vec4<f32>(signed_byte(word,0u),signed_byte(word,8u),signed_byte(word,16u),signed_byte(word,24u));
            acc=acc+(q*scale)*vec4<f32>(input[x],input[x+1u],input[x+2u],input[x+3u]);
        }
    }
    output[batch*shape.rows+row]=acc.x+acc.y+acc.z+acc.w;
}
