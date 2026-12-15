//! `replay-kit`: Alkaline Replay's editing kit.
//!
//! ```text
//! replay-kit info    <replay.akr>
//! replay-kit plan    <project.akp> <plan.akpl>
//! replay-kit encode  --size 1920x1080 --fps 60 [--subframes 4] [--codec h264|hevc|av1] [--quality 18]
//!                    [--input frames.rgba] <out.mp4>
//! ```
//!
//! `plan` compiles an edit into the per-frame cameras and replay times the client renders; `encode` takes the
//! client's raw frames (stdin by default) and makes the video. The client side of rendering a plan offline is not
//! implemented yet.

mod camera;
mod encode;
mod index;
mod project;

use std::fs::File;
use std::io::{self, BufWriter};
use std::path::Path;
use std::process::ExitCode;

fn main() -> ExitCode {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let result = match arguments.first().map(String::as_str) {
        Some("info") if arguments.len() == 2 => info(Path::new(&arguments[1])),
        Some("plan") if arguments.len() == 3 => plan(Path::new(&arguments[1]), Path::new(&arguments[2])),
        Some("encode") => encode(&arguments[1..]),
        _ => Err(usage()),
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("replay-kit: {message}");
            ExitCode::FAILURE
        }
    }
}

fn usage() -> String {
    "usage:\n  replay-kit info <replay.akr>\n  replay-kit plan <project.akp> <plan.akpl>\n  \
     replay-kit encode --size WxH --fps N [--subframes N] [--codec h264|hevc|av1] [--quality N] [--input FILE] <out>"
        .into()
}

fn info(path: &Path) -> Result<(), String> {
    let index = index::ReplayIndex::open(path).map_err(|failure| format!("{}: {failure}", path.display()))?;
    let seconds = index.duration_micros() as f64 / 1e6;
    println!("server    {}", index.server);
    println!("player    {}", index.player);
    println!("recorded  {} (epoch ms)", index.start_epoch_millis);
    println!("length    {}:{:06.3}", (seconds / 60.0) as u64, seconds % 60.0);
    println!("blocks    {}{}", index.blocks.len(), if index.finished { "" } else { " (recording cut short)" });
    for marker in &index.markers {
        println!("marker    {:>10.3} s  {}", marker.micros as f64 / 1e6, marker.label);
    }
    Ok(())
}

fn plan(project_path: &Path, out: &Path) -> Result<(), String> {
    let text = std::fs::read_to_string(project_path).map_err(|failure| format!("{}: {failure}", project_path.display()))?;
    let project = project::Project::parse(&text)?;
    // Check the edit against the recording when it is at hand (a relative path is beside the project).
    let replay = project_path.parent().unwrap_or(Path::new(".")).join(&project.replay);
    if let Ok(index) = index::ReplayIndex::open(&replay) {
        let length = index.duration_micros() as f64 / 1e6;
        if let Some(clip) = project.clips.iter().find(|clip| clip.end > length) {
            return Err(format!("a clip ends at {} s, past the recording's {length:.3} s", clip.end));
        }
    }
    let frames = project.plan();
    let file = File::create(out).map_err(|failure| format!("{}: {failure}", out.display()))?;
    project::write_plan(&project, &frames, &mut BufWriter::new(file)).map_err(|failure| failure.to_string())?;
    println!(
        "{} output frames ({} rendered), {:.2} s at {} fps",
        project.frame_count(),
        frames.len(),
        project.output_length(),
        project.fps
    );
    Ok(())
}

fn encode(arguments: &[String]) -> Result<(), String> {
    let mut size = None;
    let mut fps = None;
    let mut subframes = 1;
    let mut codec = encode::Codec::H264;
    let mut quality = 18;
    let mut input = None;
    let mut output = None;
    let mut at = 0;
    while at < arguments.len() {
        let flag = arguments[at].as_str();
        let value = || arguments.get(at + 1).cloned().ok_or_else(|| format!("{flag} needs a value"));
        let number = |text: String| text.parse::<u32>().map_err(|_| format!("{flag}: {text} is not a whole number"));
        match flag {
            "--size" => {
                let text = value()?;
                let (width, height) = text.split_once('x').ok_or("--size looks like 1920x1080")?;
                size = Some((number(width.into())?, number(height.into())?));
                at += 1;
            }
            "--fps" => {
                fps = Some(number(value()?)?);
                at += 1;
            }
            "--subframes" => {
                subframes = number(value()?)?.clamp(1, 64);
                at += 1;
            }
            "--codec" => {
                codec = encode::Codec::parse(&value()?).ok_or("--codec is h264, hevc or av1")?;
                at += 1;
            }
            "--quality" => {
                quality = number(value()?)?;
                at += 1;
            }
            "--input" => {
                input = Some(value()?);
                at += 1;
            }
            _ if output.is_none() && !flag.starts_with("--") => output = Some(flag.to_string()),
            _ => return Err(usage()),
        }
        at += 1;
    }
    let (width, height) = size.ok_or("--size is needed")?;
    let settings = encode::Settings {
        width,
        height,
        fps: fps.ok_or("--fps is needed")?,
        subframes,
        codec,
        quality,
        output: output.ok_or("name the output video")?,
    };
    let written = match input {
        Some(path) => {
            let mut file = io::BufReader::with_capacity(8 << 20, File::open(&path).map_err(|failure| format!("{path}: {failure}"))?);
            encode::encode(&settings, &mut file)
        }
        None => encode::encode(&settings, &mut io::stdin().lock()),
    }
    .map_err(|failure| failure.to_string())?;
    println!("{written} frames written to {}", settings.output);
    Ok(())
}
