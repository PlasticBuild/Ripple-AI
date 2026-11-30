//! Bounded integer-only image kernels. No Android, I/O, retained data or authority.

pub const MAX_SIDE: usize = 4096;
pub const MAX_PIXELS: usize = 4_194_304;
pub const MEDIAN_ROWS: usize = 16;
pub const RGB_ROWS: usize = 32;
pub const MAX_RGB_TILE_PIXELS: usize = MAX_SIDE * RGB_ROWS;

/// The caller supplies at most 16 output rows plus their one-row halos. At an
/// image edge the absent halo is clamped to the nearest supplied row. Alpha is
/// the unchanged center pixel; RGB medians are independent, as in the original.
pub fn median_argb_tile(input: &[u32], width: usize, first: usize, rows: usize,
    output: &mut [u32]) -> bool {
    if width == 0 || width > MAX_SIDE || rows == 0 || rows > MEDIAN_ROWS || first > 1 ||
        input.len() % width != 0 || input.len() > width * (MEDIAN_ROWS + 2) ||
        output.len() != width * rows { return false; }
    let height = input.len() / width;
    if height == 0 || first.checked_add(rows).is_none_or(|end| end > height) { return false; }
    for y in 0..rows {
        let center_y = first + y;
        for x in 0..width {
            let mut red = [0u8; 9]; let mut green = [0u8; 9]; let mut blue = [0u8; 9];
            let mut i = 0;
            for dy in -1isize..=1 {
                let iy = center_y.saturating_add_signed(dy).min(height - 1);
                for dx in -1isize..=1 {
                    let ix = x.saturating_add_signed(dx).min(width - 1);
                    let c = input[iy * width + ix];
                    red[i] = (c >> 16) as u8; green[i] = (c >> 8) as u8; blue[i] = c as u8;
                    i += 1;
                }
            }
            red.sort_unstable(); green.sort_unstable(); blue.sort_unstable();
            output[y * width + x] = (input[center_y * width + x] & 0xff00_0000) |
                ((red[4] as u32) << 16) | ((green[4] as u32) << 8) | blue[4] as u32;
        }
    }
    true
}

/// Exact integer alpha-on-white packing used before the existing vision JNI.
/// Input values are Android getPixels ARGB integers, never raw premultiplied
/// Bitmap storage. This deliberately keeps decoding/scaling in Android.
pub fn white_rgb(input: &[u32], output: &mut [u8]) -> bool {
    if input.is_empty() || input.len() > MAX_RGB_TILE_PIXELS ||
        output.len() != input.len() * 3 { return false; }
    for (pixel, rgb) in input.iter().zip(output.chunks_exact_mut(3)) {
        let alpha = pixel >> 24;
        for (i, shift) in [16, 8, 0].into_iter().enumerate() {
            rgb[i] = ((((pixel >> shift) & 255) * alpha + 255 * (255 - alpha)) / 255) as u8;
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    fn reference(input: &[u32], w: usize, h: usize) -> Vec<u32> {
        (0..w*h).map(|i| {
            let (x,y) = (i%w,i/w);
            let channel = |shift: u32| {
                let mut values = Vec::new();
                for dy in -1isize..=1 { for dx in -1isize..=1 {
                    let ix=(x as isize+dx).clamp(0,w as isize-1) as usize;
                    let iy=(y as isize+dy).clamp(0,h as isize-1) as usize;
                    values.push((input[iy*w+ix] >> shift) & 255);
                }}
                values.sort(); values[4]
            };
            (input[i]&0xff00_0000) | (channel(16)<<16) | (channel(8)<<8) | channel(0)
        }).collect()
    }
    #[test] fn single_pixel_and_center_alpha_are_unchanged() {
        let mut one=[0]; assert!(median_argb_tile(&[0x1280_40ff],1,0,1,&mut one));
        assert_eq!(one,[0x1280_40ff]);
        let input=[0x1100_0000,0x2200_0000,0x3300_0000,0x4400_0000,
            0x55ff_ffff,0x6600_0000,0x7700_0000,0x8800_0000,0x9900_0000];
        let mut out=[0;9]; assert!(median_argb_tile(&input,3,0,3,&mut out));
        assert_eq!(out[4],0x5500_0000);
    }
    #[test] fn tiled_output_matches_independent_clamped_reference_at_every_boundary() {
        for (w,h) in [(1,1),(1,33),(2,2),(7,15),(17,16),(17,17),(31,33)] {
            let mut seed=0x8123_4567u32;
            let input:Vec<_>=(0..w*h).map(|_|{seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);seed}).collect();
            let mut actual=vec![0;w*h];
            for y in (0..h).step_by(MEDIAN_ROWS) {
                let rows=MEDIAN_ROWS.min(h-y); let top=y.saturating_sub(1); let bottom=(y+rows+1).min(h);
                assert!(median_argb_tile(&input[top*w..bottom*w],w,y-top,rows,&mut actual[y*w..(y+rows)*w]));
            }
            assert_eq!(actual,reference(&input,w,h));
        }
    }
    #[test] fn malformed_tiles_fail_before_writing_output() {
        for (w,first,rows) in [(0,0,1),(4097,0,1),(1,2,1),(1,0,17),(2,0,1),(1,0,0)] {
            let mut output=[0xdead_beef];
            assert!(!median_argb_tile(&[0],w,first,rows,&mut output)); assert_eq!(output,[0xdead_beef]);
        }
    }
    #[test] fn white_rgb_matches_all_alpha_values_and_integer_rounding() {
        let input:Vec<_>=(0..=255).map(|a| (a<<24)|0x0071_c20d).collect();
        let mut output=vec![0;input.len()*3]; assert!(white_rgb(&input,&mut output));
        for (i,alpha) in (0..=255).enumerate() { for (c,value) in [0x71,0xc2,0x0d].into_iter().enumerate() {
            assert_eq!(output[i*3+c],((value*alpha+255*(255-alpha))/255) as u8);
        }}
        assert_eq!(&output[..3],&[255,255,255]); assert_eq!(&output[765..],&[0x71,0xc2,0x0d]);
    }
    #[test] fn rgb_bounds_leave_destination_unchanged() {
        let mut output=[7;2]; assert!(!white_rgb(&[0],&mut output)); assert_eq!(output,[7;2]);
        assert!(!white_rgb(&[],&mut []));
        let too_many=vec![0;MAX_RGB_TILE_PIXELS+1];
        assert!(!white_rgb(&too_many,&mut vec![0;too_many.len()*3]));
    }
}
