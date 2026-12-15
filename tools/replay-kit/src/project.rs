//! An edit of a replay: which stretches of it to show at what speed, the camera path, and the output format;
//! and the render plan it compiles to, one camera and replay time per rendered frame.
//!
//! Project file (text, one statement per line, `#` starts a comment; times in seconds):
//!
//! ```text
//! replay  2026-11-06_21-04-55_mc.example.net.akr
//! output  1920 1080 60          # width height frames-per-second
//! subframes 4                   # frames rendered per output frame, blended into motion blur (1 = none)
//! clip    10.0 25.5 1.0         # replay start, replay end, speed (0.5 = slow motion)
//! clip    40.0 44.0 0.25
//! key     0.0  100 70 200  90 10 70   # output time, x y z, yaw pitch, fov
//! key     6.0  110 72 190 120 15 70
//! ```

use crate::camera::{CameraPath, Keyframe};
use std::io::{self, Write};

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Clip {
    pub start: f64,
    pub end: f64,
    pub speed: f64,
}

impl Clip {
    /// Seconds this clip lasts on the output timeline.
    pub fn output_length(&self) -> f64 {
        (self.end - self.start) / self.speed
    }
}

#[derive(Debug, Clone)]
pub struct Project {
    pub replay: String,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub subframes: u32,
    pub clips: Vec<Clip>,
    pub camera: CameraPath,
}

impl Project {
    pub fn parse(text: &str) -> Result<Project, String> {
        let mut replay = None;
        let mut output = None;
        let mut subframes = 1;
        let mut clips = Vec::new();
        let mut keys = Vec::new();
        for (number, raw) in text.lines().enumerate() {
            let line = raw.split('#').next().unwrap_or("").trim();
            if line.is_empty() {
                continue;
            }
            let mut words = line.split_whitespace();
            let keyword = words.next().unwrap_or("");
            let rest: Vec<&str> = words.collect();
            let at = |message: &str| format!("line {}: {message}", number + 1);
            let numbers = |count: usize| -> Result<Vec<f64>, String> {
                if rest.len() != count {
                    return Err(at(&format!("{keyword} takes {count} values, not {}", rest.len())));
                }
                rest.iter()
                    .map(|word| word.parse::<f64>().ok().filter(|value| value.is_finite()).ok_or_else(|| at(&format!("{word} is not a number"))))
                    .collect()
            };
            match keyword {
                "replay" => replay = Some(rest.join(" ")),
                "output" => {
                    let values = numbers(3)?;
                    if values.iter().any(|value| *value < 1.0 || value.fract() != 0.0) || values[0] % 2.0 != 0.0 || values[1] % 2.0 != 0.0 {
                        return Err(at("output is an even width and height and a whole frame rate"));
                    }
                    output = Some((values[0] as u32, values[1] as u32, values[2] as u32));
                }
                "subframes" => {
                    let value = numbers(1)?[0];
                    if !(1.0..=64.0).contains(&value) || value.fract() != 0.0 {
                        return Err(at("subframes is a whole number from 1 to 64"));
                    }
                    subframes = value as u32;
                }
                "clip" => {
                    let values = numbers(3)?;
                    if values[0] < 0.0 || values[1] <= values[0] || values[2] <= 0.0 {
                        return Err(at("a clip runs forward from a start at or after 0, at a speed above 0"));
                    }
                    clips.push(Clip { start: values[0], end: values[1], speed: values[2] });
                }
                "key" => {
                    let values = numbers(7)?;
                    keys.push(Keyframe {
                        time: values[0],
                        position: [values[1], values[2], values[3]],
                        yaw: values[4],
                        pitch: values[5],
                        fov: values[6],
                    });
                }
                other => return Err(at(&format!("unknown statement {other}"))),
            }
        }
        let replay = replay.ok_or("the project names no replay")?;
        let (width, height, fps) = output.ok_or("the project has no output line")?;
        if clips.is_empty() {
            return Err("the project has no clip".into());
        }
        Ok(Project { replay, width, height, fps, subframes, clips, camera: CameraPath::new(keys)? })
    }

    /// Seconds of output video.
    pub fn output_length(&self) -> f64 {
        self.clips.iter().map(Clip::output_length).sum()
    }

    /// The replay time (seconds) shown at `output` seconds into the video.
    pub fn replay_time(&self, output: f64) -> f64 {
        let mut remaining = output.max(0.0);
        for clip in &self.clips {
            let length = clip.output_length();
            if remaining < length {
                return clip.start + remaining * clip.speed;
            }
            remaining -= length;
        }
        self.clips.last().map_or(0.0, |clip| clip.end)
    }

    /// Output frames in the video.
    pub fn frame_count(&self) -> u64 {
        (self.output_length() * self.fps as f64).round() as u64
    }

    /// Writes the render plan (see `write_plan`) for every rendered frame.
    pub fn plan(&self) -> Vec<PlannedFrame> {
        let frames = self.frame_count();
        let mut plan = Vec::with_capacity((frames * self.subframes as u64) as usize);
        for frame in 0..frames {
            for sub in 0..self.subframes {
                // Sub-frames spread over the frame's first half: a 180-degree shutter, as film cameras blur.
                let shutter = if self.subframes == 1 { 0.0 } else { 0.5 * sub as f64 / self.subframes as f64 };
                let output = (frame as f64 + shutter) / self.fps as f64;
                let pose = self.camera.sample(output);
                plan.push(PlannedFrame {
                    replay_micros: (self.replay_time(output) * 1e6).round() as u64,
                    position: pose.position,
                    yaw: pose.yaw as f32,
                    pitch: pose.pitch as f32,
                    fov: pose.fov as f32,
                    last_subframe: sub + 1 == self.subframes,
                });
            }
        }
        plan
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PlannedFrame {
    pub replay_micros: u64,
    pub position: [f64; 3],
    pub yaw: f32,
    pub pitch: f32,
    pub fov: f32,
    /// The frame completes an output frame (the encoder blends from the previous one up to here).
    pub last_subframe: bool,
}

pub const PLAN_MAGIC: u32 = 0x414B_504C; // "AKPL"
pub const PLAN_VERSION: u16 = 1;

/// The render plan the client's offline renderer reads, big-endian:
/// `"AKPL" u16 version  u32 width  u32 height  u32 fps  u32 subframes  u64 frames`, then per rendered frame
/// `u64 replay time (us)  f64 x y z  f32 yaw pitch fov  u8 flags (1: last sub-frame of an output frame)`.
pub fn write_plan<W: Write>(project: &Project, plan: &[PlannedFrame], out: &mut W) -> io::Result<()> {
    out.write_all(&PLAN_MAGIC.to_be_bytes())?;
    out.write_all(&PLAN_VERSION.to_be_bytes())?;
    for value in [project.width, project.height, project.fps, project.subframes] {
        out.write_all(&value.to_be_bytes())?;
    }
    out.write_all(&(plan.len() as u64).to_be_bytes())?;
    for frame in plan {
        out.write_all(&frame.replay_micros.to_be_bytes())?;
        for axis in frame.position {
            out.write_all(&axis.to_be_bytes())?;
        }
        for value in [frame.yaw, frame.pitch, frame.fov] {
            out.write_all(&value.to_be_bytes())?;
        }
        out.write_all(&[frame.last_subframe as u8])?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const PROJECT: &str = "\
        replay session.akr\n\
        output 1280 720 30 # HD\n\
        subframes 2\n\
        clip 10 20 1\n\
        clip 40 41 0.5\n\
        key 0 0 64 0 0 0 70\n\
        key 12 12 64 0 90 0 70\n";

    #[test]
    fn clips_map_output_time_to_replay_time() {
        let project = Project::parse(PROJECT).unwrap();
        assert_eq!(project.output_length(), 12.0);
        assert_eq!(project.replay_time(0.0), 10.0);
        assert_eq!(project.replay_time(9.5), 19.5);
        // The second clip plays a second of replay over two seconds of video.
        assert_eq!(project.replay_time(11.0), 40.5);
        assert_eq!(project.replay_time(99.0), 41.0);
        assert_eq!(project.frame_count(), 360);
    }

    #[test]
    fn the_plan_has_every_subframe_and_marks_frame_ends() {
        let project = Project::parse(PROJECT).unwrap();
        let plan = project.plan();
        assert_eq!(plan.len(), 720);
        assert!(!plan[0].last_subframe && plan[1].last_subframe);
        assert_eq!(plan[0].replay_micros, 10_000_000);
        // Sub-frame 1 of frame 0 is a quarter frame later (half a shutter of two).
        assert_eq!(plan[1].replay_micros, 10_000_000 + (0.25 / 30.0 * 1e6_f64).round() as u64);
        let mut bytes = Vec::new();
        write_plan(&project, &plan, &mut bytes).unwrap();
        assert_eq!(bytes.len(), 30 + 720 * 45);
        assert_eq!(&bytes[0..4], b"AKPL");
    }

    #[test]
    fn mistakes_name_their_line() {
        let error = Project::parse("replay a.akr\noutput 1281 720 30\n").unwrap_err();
        assert!(error.starts_with("line 2"), "{error}");
        assert!(Project::parse("replay a.akr\noutput 1280 720 30\nkey 0 0 0 0 0 0 70\n").unwrap_err().contains("no clip"));
        assert!(Project::parse("replay a.akr\noutput 1280 720 30\nclip 5 4 1\n").unwrap_err().starts_with("line 3"));
    }
}
