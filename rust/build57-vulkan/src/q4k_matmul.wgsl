struct Shape { rows: u32, cols: u32, batch: u32, pad: u32 };
@group(0) @binding(0) var<storage,read> weights: array<u32>;
@group(0) @binding(1) var<storage,read> input: array<f32>;
@group(0) @binding(2) var<storage,read_write> output: array<f32>;
@group(0) @binding(3) var<uniform> shape: Shape;

fn scale_byte(base: u32, index: u32) -> u32 {
    return (weights[base+1u+index/4u] >> ((index%4u)*8u)) & 255u;
}

@compute @workgroup_size(64)
fn main(@builtin(global_invocation_id) id: vec3<u32>) {
    let row=id.x;
    let batch=id.y;
    if row>=shape.rows || batch>=shape.batch { return; }
    var acc=vec4<f32>(0.0);
    let blocks=shape.cols/256u;
    for(var block=0u; block<blocks; block=block+1u) {
        let base=(row*blocks+block)*36u;
        let halves=unpack2x16float(weights[base]);
        for(var group=0u; group<8u; group=group+1u) {
            var scale=0u;
            var minimum=0u;
            if group<4u {
                scale=scale_byte(base,group) & 63u;
                minimum=scale_byte(base,group+4u) & 63u;
            } else {
                let tail=scale_byte(base,group+4u);
                scale=(tail & 15u) | ((scale_byte(base,group-4u)>>6u)<<4u);
                minimum=(tail>>4u) | ((scale_byte(base,group)>>6u)<<4u);
            }
            let d=halves.x*f32(scale);
            let m=halves.y*f32(minimum);
            let shift=(group%2u)*4u;
            for(var j=0u; j<8u; j=j+1u) {
                let packed=weights[base+4u+(group/2u)*8u+j];
                let q=vec4<f32>(
                    f32((packed>>shift) & 15u),
                    f32((packed>>(8u+shift)) & 15u),
                    f32((packed>>(16u+shift)) & 15u),
                    f32((packed>>(24u+shift)) & 15u));
                let x=batch*shape.cols+block*256u+group*32u+j*4u;
                acc=acc+(q*d-vec4<f32>(m))*vec4<f32>(input[x],input[x+1u],input[x+2u],input[x+3u]);
            }
        }
    }
    output[batch*shape.rows+row]=acc.x+acc.y+acc.z+acc.w;
}
