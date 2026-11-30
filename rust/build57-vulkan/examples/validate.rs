#[cfg(feature="vulkan")]
fn main() -> Result<(),Box<dyn std::error::Error>> {
    use ripple_vulkan::{Cancellation,Q4KMatrix,Q8Matrix,Q8Block,VulkanDevice,ComputeError};
    use std::sync::{Arc,atomic::{AtomicUsize,Ordering}};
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
        for iteration in 1..=3 {
            println!("stage=mul format=q8 rows={rows} cols={cols} batch={batch} iteration={iteration}");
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
    let q8_cases=cases;
    for &(rows,cols,batch) in &[(1,256,1),(65,512,3),(17,1024,8),(128,256,3)] {
        let mut raw=Vec::with_capacity(rows*(cols/256)*144);
        let halves=[0x0000u16,0x0001,0x03ff,0x0400,0x1400,0x1c00,0x2000,0x8001,0x9c00];
        for index in 0..rows*(cols/256) {
            raw.extend_from_slice(&halves[index%halves.len()].to_le_bytes());
            raw.extend_from_slice(&halves[(index+4)%halves.len()].to_le_bytes());
            for _ in 0..140 {raw.push((random()>>24) as u8);}
        }
        let w=Q4KMatrix::new(rows,cols,raw)?;
        let x:Vec<f32>=(0..batch*cols).map(|_|((random()%2000) as f32-1000.)/1000.).collect();
        let cancel=Cancellation::default();
        let expected=w.mul_reference(&x,&cancel)?;
        let weights=gpu.upload_q4k(&w,&cancel)?;
        assert_eq!(weights.resident_bytes(),(rows*(cols/256)*144) as u64);
        for iteration in 1..=3 {
            println!("stage=mul format=q4k rows={rows} cols={cols} batch={batch} iteration={iteration}");
            let actual=gpu.mul(&weights,&x,&cancel,Instant::now()+Duration::from_secs(10))?;
            for (&a,&e) in actual.iter().zip(&expected) {
                let error=(a-e).abs();worst=worst.max(error);
                if error>3e-4+2e-5*e.abs() {return Err(format!("Q4_K mismatch {rows}x{cols} batch{batch}: {a} vs {e}").into());}
            }
            cases+=1;
        }
        let cancelled=Cancellation::default();cancelled.cancel();
        if !matches!(gpu.upload_q4k(&w,&cancelled),Err(ComputeError::Cancelled)) {return Err("Q4_K upload cancel failed".into());}
        if !matches!(gpu.mul(&weights,&x,&cancelled,Instant::now()+Duration::from_secs(1)),Err(ComputeError::Cancelled)) {return Err("Q4_K cancel failed".into());}
        if !matches!(gpu.mul(&weights,&x,&cancel,Instant::now()),Err(ComputeError::Deadline)) {return Err("Q4_K deadline failed".into());}
        assert!(!gpu.is_retired());
        drop(weights);assert_eq!(gpu.resident_bytes(),0);
    }
    // One-hot columns isolate every scale group boundary and the final nibble/block.
    let columns=[0usize,31,32,63,64,95,96,127,128,159,160,191,192,223,224,255,256,511];
    let mut raw=Vec::new();
    for index in 0..6 {
        raw.extend_from_slice(&0x1c00u16.to_le_bytes());
        raw.extend_from_slice(&0x1800u16.to_le_bytes());
        for scale in 0..12 {raw.push((index*37+scale*29+193) as u8);}
        for quant in 0..128 {raw.push((index*41+quant*17+15) as u8);}
    }
    let w=Q4KMatrix::new(3,512,raw)?;
    let mut x=vec![0.;columns.len()*512];
    for (batch,&column) in columns.iter().enumerate() {x[batch*512+column]=1.;}
    let cancel=Cancellation::default();
    let expected=w.mul_reference(&x,&cancel)?;
    let weights=gpu.upload_q4k(&w,&cancel)?;
    println!("stage=mul format=q4k rows=3 cols=512 batch={} iteration=1 fixture=one_hot",columns.len());
    let actual=gpu.mul(&weights,&x,&cancel,Instant::now()+Duration::from_secs(10))?;
    for (&a,&e) in actual.iter().zip(&expected) {
        let error=(a-e).abs();worst=worst.max(error);
        if error>3e-4+2e-5*e.abs() {return Err(format!("Q4_K isolated nibble mismatch: {a} vs {e}").into());}
    }
    cases+=1;
    drop(weights);assert_eq!(gpu.resident_bytes(),0);

    // The fourth probe is after queue submission; a pre-submit rejection fails the retirement assertion.
    for q4k in [false,true] {
        let terminal_gpu=VulkanDevice::open(64*1024*1024,allow_software)?;
        let cancel=Cancellation::default();
        let resident=if q4k {
            terminal_gpu.upload_q4k(&w,&cancel)?
        } else {
            terminal_gpu.upload(&Q8Matrix::new(1,512,vec![Q8Block{scale:0.5,values:[1;32]};16])?,&cancel)?
        };
        let probes=Arc::new(AtomicUsize::new(0));let counter=probes.clone();
        let after_submit=Cancellation::with_probe(Arc::new(move || counter.fetch_add(1,Ordering::AcqRel)>=3));
        println!("stage=submitted_cancel format={} rows={} cols=512 batch=1 iteration=1",if q4k {"q4k"} else {"q8"},if q4k {3} else {1});
        if !matches!(terminal_gpu.mul(&resident,&x[..512],&after_submit,Instant::now()+Duration::from_secs(10)),Err(ComputeError::Cancelled)) {
            return Err("submitted cancellation was not rejected".into());
        }
        assert!(terminal_gpu.is_retired());
        assert!(matches!(terminal_gpu.mul(&resident,&x[..512],&cancel,Instant::now()+Duration::from_secs(1)),Err(ComputeError::Retired)|Err(ComputeError::Device(_))));
        drop(resident);assert_eq!(terminal_gpu.resident_bytes(),0);
    }
    println!("PASS q8Cases={q8_cases} q4kCases={} submittedCancellationCases=2 worstAbsoluteError={worst} residentBytes={}",cases-q8_cases,gpu.resident_bytes());
    Ok(())
}
#[cfg(not(feature="vulkan"))]
fn main() { panic!("validation requires --features vulkan"); }
