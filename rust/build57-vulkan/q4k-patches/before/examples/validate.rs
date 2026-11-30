#[cfg(feature="vulkan")]
fn main() -> Result<(),Box<dyn std::error::Error>> {
    use ripple_vulkan::{Cancellation,Q8Matrix,Q8Block,VulkanDevice,ComputeError};
    use std::time::{Duration,Instant};
    let allow_software=std::env::args().any(|s|s=="--allow-software-test");
    let gpu=VulkanDevice::open(64*1024*1024,allow_software)?;
    println!("backend=Vulkan info={:?}",gpu.info());
    let mut seed=29u32;
    let mut random=|| {seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);seed};
    let mut cases=0usize; let mut worst=0.0f32;
    for &(rows,cols,batch) in &[(1,32,1),(65,64,1),(17,1024,3),(128,256,8)] {
        let mut blocks=vec![];
        for _ in 0..rows*(cols/32) {
            let mut values=[0i8;32];for v in &mut values {*v=(random()>>24) as i8;}
            let scale=((random()%1000) as f32-500.)/10000.;
            blocks.push(Q8Block{scale,values});
        }
        let w=Q8Matrix::new(rows,cols,blocks)?;
        let x:Vec<f32>=(0..batch*cols).map(|_|((random()%2000) as f32-1000.)/1000.).collect();
        let cancel=Cancellation::default();
        let expected=w.mul_reference(&x,&cancel)?;
        let weights=gpu.upload(&w,&cancel)?;
        for _ in 0..3 {
            let actual=gpu.mul(&weights,&x,&cancel,Instant::now()+Duration::from_secs(10))?;
            for (&a,&e) in actual.iter().zip(&expected) {
                let error=(a-e).abs();worst=worst.max(error);
                if error>3e-4+2e-5*e.abs() {return Err(format!("numerical mismatch {rows}x{cols} batch{batch}: {a} vs {e}").into());}
            }
            cases+=1;
        }
        let cancelled=Cancellation::default();cancelled.cancel();
        if !matches!(gpu.mul(&weights,&x,&cancelled,Instant::now()+Duration::from_secs(1)),Err(ComputeError::Cancelled)) {return Err("cancel failed".into());}
        if !matches!(gpu.mul(&weights,&x,&cancel,Instant::now()),Err(ComputeError::Deadline)) {return Err("deadline failed".into());}
        assert!(!gpu.is_retired()); // neither rejected request was submitted.
        drop(weights);assert_eq!(gpu.resident_bytes(),0);
    }
    println!("PASS cases={cases} worstAbsoluteError={worst} residentBytes={}",gpu.resident_bytes());
    Ok(())
}
#[cfg(not(feature="vulkan"))]
fn main() { panic!("validation requires --features vulkan"); }
