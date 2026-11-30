//! Synchronous borrowed tile adapter. Only JNI-owned scratch buffers cross this
//! boundary. No Java pin, pointer, pixel buffer or owner is retained or logged.
use ripple_core::image;
use std::mem::size_of;

fn disjoint<T,U>(input:*const T,n:usize,output:*mut U,m:usize)->bool {
    let a=input as usize; let b=output as usize;
    let Some(end_a)=n.checked_mul(size_of::<T>()).and_then(|n|a.checked_add(n)) else {return false};
    let Some(end_b)=m.checked_mul(size_of::<U>()).and_then(|m|b.checked_add(m)) else {return false};
    end_a<=b || end_b<=a
}

/// # Safety
/// Input/output are non-overlapping live JNI-wrapper-owned arrays with the exact
/// supplied lengths. They remain readable/writable until return, are not shared
/// with another thread, and this adapter never retains either borrow.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_image_median_argb_tile(input:*const u32,len:usize,
    width:usize,first:usize,rows:usize,output:*mut u32,output_len:usize)->i32 {
    if input.is_null() || output.is_null() || !input.is_aligned() || !output.is_aligned() ||
        len>image::MAX_SIDE*(image::MEDIAN_ROWS+2) || output_len>image::MAX_SIDE*image::MEDIAN_ROWS ||
        !disjoint(input,len,output,output_len) {return 0;}
    // SAFETY: bounded lengths checked above; the sole caller owns both buffers.
    let (input,output)=unsafe {(std::slice::from_raw_parts(input,len),std::slice::from_raw_parts_mut(output,output_len))};
    image::median_argb_tile(input,width,first,rows,output) as i32
}

/// # Safety
/// Same synchronous, non-overlapping JNI scratch-buffer contract as median.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_image_white_rgb(input:*const u32,len:usize,
    output:*mut u8,output_len:usize)->i32 {
    if input.is_null() || output.is_null() || !input.is_aligned() ||
        len>image::MAX_RGB_TILE_PIXELS || output_len>image::MAX_RGB_TILE_PIXELS*3 ||
        !disjoint(input,len,output,output_len) {return 0;}
    // SAFETY: the checked JNI owner supplies both exact bounded scratch arrays.
    let (input,output)=unsafe {(std::slice::from_raw_parts(input,len),std::slice::from_raw_parts_mut(output,output_len))};
    image::white_rgb(input,output) as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn null_overbound_and_overlapping_buffers_fail_without_dereferencing() {
        let input=[0u32]; let mut out=[0u32];
        // SAFETY: every invalid range is rejected before constructing a slice.
        unsafe {
            assert_eq!(ripple_image_median_argb_tile(std::ptr::null(),0,1,0,1,out.as_mut_ptr(),1),0);
            assert_eq!(ripple_image_median_argb_tile(input.as_ptr(),usize::MAX,1,0,1,out.as_mut_ptr(),1),0);
            assert_eq!(ripple_image_median_argb_tile(out.as_ptr(),1,1,0,1,out.as_mut_ptr(),1),0);
            assert_eq!(ripple_image_white_rgb(input.as_ptr(),image::MAX_RGB_TILE_PIXELS+1,std::ptr::null_mut(),0),0);
        }
    }
    #[test] fn borrowed_tiles_return_exact_data_without_retaining_input() {
        let input=[0x8071_c20du32]; let original=input;
        let mut argb=[0]; let mut rgb=[0;3];
        // SAFETY: distinct live arrays own these exact lengths until both calls return.
        unsafe {
            assert_eq!(ripple_image_median_argb_tile(input.as_ptr(),1,1,0,1,argb.as_mut_ptr(),1),1);
            assert_eq!(ripple_image_white_rgb(input.as_ptr(),1,rgb.as_mut_ptr(),3),1);
        }
        assert_eq!(argb,input); assert_eq!(input,original); assert_eq!(rgb,[183,224,133]);
    }
}
