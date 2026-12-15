//! Turns rendered frames into a video: optional motion blur, then ffmpeg.
//!
//! Frames arrive as raw RGBA8 (sRGB), one after another, `subframes` per output frame. Sub-frames are averaged in
//! linear light, not on the encoded values: averaging sRGB bytes darkens every moving edge, the usual look of cheap
//! motion blur.

use std::io::{self, Read, Write};
use std::process::{Command, Stdio};

/// Video codecs, by the ffmpeg encoder that makes each.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Codec {
    H264,
    Hevc,
    Av1,
}

impl Codec {
    pub fn parse(name: &str) -> Option<Codec> {
        match name {
            "h264" => Some(Codec::H264),
            "hevc" | "h265" => Some(Codec::Hevc),
            "av1" => Some(Codec::Av1),
            _ => None,
        }
    }

    fn encoder(self) -> &'static str {
        match self {
            Codec::H264 => "libx264",
            Codec::Hevc => "libx265",
            Codec::Av1 => "libsvtav1",
        }
    }
}

#[derive(Debug, Clone)]
pub struct Settings {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub subframes: u32,
    pub codec: Codec,
    /// Constant quality (lower is better; ffmpeg's CRF scale for the codec).
    pub quality: u32,
    pub output: String,
}

/// sRGB-to-linear and back, as tables: 8-bit in, 16-bit linear, 12-bit linear index out.
pub struct Blender {
    to_linear: [u16; 256],
    to_srgb: Vec<u8>,
    sums: Vec<u32>,
    pixels: usize,
}

const LINEAR_MAX: f64 = 65535.0;
const SRGB_STEPS: usize = 4096;

impl Blender {
    pub fn new(width: u32, height: u32) -> Blender {
        let mut to_linear = [0u16; 256];
        for (value, slot) in to_linear.iter_mut().enumerate() {
            let c = value as f64 / 255.0;
            let linear = if c <= 0.04045 { c / 12.92 } else { ((c + 0.055) / 1.055).powf(2.4) };
            *slot = (linear * LINEAR_MAX).round() as u16;
        }
        let to_srgb = (0..SRGB_STEPS)
            .map(|step| {
                let linear = step as f64 / (SRGB_STEPS - 1) as f64;
                let c = if linear <= 0.0031308 { linear * 12.92 } else { 1.055 * linear.powf(1.0 / 2.4) - 0.055 };
                (c * 255.0).round().clamp(0.0, 255.0) as u8
            })
            .collect();
        let pixels = width as usize * height as usize;
        Blender { to_linear, to_srgb, sums: vec![0; pixels * 4], pixels }
    }

    /// Adds one sub-frame (RGBA8, `width * height * 4` bytes).
    pub fn add(&mut self, frame: &[u8]) {
        for (index, (sum, &value)) in self.sums.iter_mut().zip(frame).enumerate() {
            // Alpha is coverage, not light: it averages as it is.
            *sum += if index % 4 == 3 { value as u32 * 257 } else { self.to_linear[value as usize] as u32 };
        }
    }

    /// The average of the `count` sub-frames added since the last call, into `out`; starts the next frame.
    pub fn finish(&mut self, count: u32, out: &mut [u8]) {
        let scale = (SRGB_STEPS - 1) as f64 / (LINEAR_MAX * count as f64);
        for (index, (sum, slot)) in self.sums.iter_mut().zip(out.iter_mut()).enumerate() {
            *slot = if index % 4 == 3 {
                ((*sum as f64 / (257.0 * count as f64)).round()) as u8
            } else {
                self.to_srgb[((*sum as f64 * scale).round() as usize).min(SRGB_STEPS - 1)]
            };
            *sum = 0;
        }
        debug_assert_eq!(out.len(), self.pixels * 4);
    }
}

/// Reads frames from `input` until it ends, blends each output frame's sub-frames and pipes them to ffmpeg.
/// Returns the number of output frames written.
pub fn encode<R: Read>(settings: &Settings, input: &mut R) -> io::Result<u64> {
    let frame_bytes = settings.width as usize * settings.height as usize * 4;
    let mut ffmpeg = Command::new("ffmpeg")
        .args(["-hide_banner", "-loglevel", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgba"])
        .args(["-s", &format!("{}x{}", settings.width, settings.height)])
        .args(["-r", &settings.fps.to_string(), "-i", "-"])
        .args(["-c:v", settings.codec.encoder(), "-crf", &settings.quality.to_string(), "-pix_fmt", "yuv420p"])
        .arg(&settings.output)
        .stdin(Stdio::piped())
        .spawn()
        .map_err(|failure| io::Error::new(failure.kind(), format!("ffmpeg could not start: {failure}")))?;
    let mut pipe = ffmpeg.stdin.take().expect("piped stdin");
    let mut blender = Blender::new(settings.width, settings.height);
    let mut frame = vec![0u8; frame_bytes];
    let mut blended = vec![0u8; frame_bytes];
    let mut written = 0u64;
    let result = (|| -> io::Result<()> {
        loop {
            for sub in 0..settings.subframes {
                if !read_frame(input, &mut frame)? {
                    if sub != 0 {
                        eprintln!("replay-kit: the input ended inside an output frame; its sub-frames were dropped");
                    }
                    return Ok(());
                }
                if settings.subframes == 1 {
                    pipe.write_all(&frame)?;
                } else {
                    blender.add(&frame);
                }
            }
            if settings.subframes > 1 {
                blender.finish(settings.subframes, &mut blended);
                pipe.write_all(&blended)?;
            }
            written += 1;
        }
    })();
    drop(pipe);
    let status = ffmpeg.wait()?;
    result?;
    if !status.success() {
        return Err(io::Error::other(format!("ffmpeg failed ({status})")));
    }
    Ok(written)
}

/// Fills `frame`; false at a clean end of input, an error for a partial frame.
fn read_frame<R: Read>(input: &mut R, frame: &mut [u8]) -> io::Result<bool> {
    let mut filled = 0;
    while filled < frame.len() {
        match input.read(&mut frame[filled..]) {
            Ok(0) if filled == 0 => return Ok(false),
            Ok(0) => return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "the input ended inside a frame")),
            Ok(read) => filled += read,
            Err(failure) if failure.kind() == io::ErrorKind::Interrupted => {}
            Err(failure) => return Err(failure),
        }
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_subframe_comes_back_unchanged() {
        let mut blender = Blender::new(16, 16);
        let frame: Vec<u8> = (0..16 * 16 * 4).map(|index| (index * 7 % 256) as u8).collect();
        blender.add(&frame);
        let mut out = vec![0u8; frame.len()];
        blender.finish(1, &mut out);
        assert_eq!(out, frame);
    }

    #[test]
    fn black_and_white_blend_to_linear_middle_gray() {
        let mut blender = Blender::new(1, 1);
        blender.add(&[0, 0, 0, 255]);
        blender.add(&[255, 255, 255, 255]);
        let mut out = [0u8; 4];
        blender.finish(2, &mut out);
        // Half the light is sRGB 188, not the 128 that averaging bytes gives.
        assert_eq!(out, [188, 188, 188, 255]);
    }

    #[test]
    fn codecs_parse_by_name() {
        assert_eq!(Codec::parse("h265"), Some(Codec::Hevc));
        assert_eq!(Codec::parse("vp9"), None);
    }
}
