//! Camera paths through keyframes: centripetal Catmull-Rom splines.
//!
//! Shape and timing are separate. The shape is a centripetal spline (alpha = 0.5) over all six channels: it never
//! forms cusps or self-intersections within a segment and overshoots far less than the uniform spline, so a path
//! through unevenly spaced keyframes stays where the editor put it. The timing maps output time to the spline's
//! parameter with a monotone cubic (Fritsch-Butland), so the camera passes each keyframe at its time, never backs
//! up, and its velocity has no jump at a keyframe: mapping time linearly per segment would make the speed change
//! abruptly at every key, the judder cheap replay cameras have. Angles are unwrapped first (each yaw takes the
//! shortest turn from the one before), so a path across 180 degrees turns the short way.

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Keyframe {
    /// Seconds on the output timeline.
    pub time: f64,
    pub position: [f64; 3],
    /// Degrees, Minecraft's convention (yaw 0 faces +Z, pitch positive looks down).
    pub yaw: f64,
    pub pitch: f64,
    pub fov: f64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct CameraPose {
    pub position: [f64; 3],
    pub yaw: f64,
    pub pitch: f64,
    pub fov: f64,
}

#[derive(Debug, Clone)]
pub struct CameraPath {
    keys: Vec<Keyframe>,
    /// The spline parameter at each key (centripetal knots).
    knots: Vec<f64>,
    /// d(knot)/d(time) at each key, for the monotone timing cubic.
    slopes: Vec<f64>,
}

impl CameraPath {
    /// A path through `keys`, sorted by time. Yaws are unwrapped so consecutive keys differ by at most 180 degrees.
    pub fn new(mut keys: Vec<Keyframe>) -> Result<CameraPath, String> {
        if keys.is_empty() {
            return Err("a camera path needs at least one keyframe".into());
        }
        keys.sort_by(|a, b| a.time.total_cmp(&b.time));
        for pair in keys.windows(2) {
            if pair[1].time - pair[0].time < 1e-9 {
                return Err(format!("two keyframes share the time {}", pair[0].time));
            }
        }
        for index in 1..keys.len() {
            let previous = keys[index - 1].yaw;
            let turn = (keys[index].yaw - previous + 180.0).rem_euclid(360.0) - 180.0;
            keys[index].yaw = previous + turn;
        }
        let mut knots = vec![0.0; keys.len()];
        for index in 1..keys.len() {
            knots[index] = knot(knots[index - 1], &channels(&keys[index - 1]), &channels(&keys[index]));
        }
        let slopes = timing_slopes(&keys, &knots);
        Ok(CameraPath { keys, knots, slopes })
    }

    #[cfg(test)]
    pub fn keys(&self) -> &[Keyframe] {
        &self.keys
    }

    /// The pose at `time` seconds; before the first or after the last key the path holds still.
    pub fn sample(&self, time: f64) -> CameraPose {
        let keys = &self.keys;
        let last = keys.len() - 1;
        if keys.len() == 1 || time <= keys[0].time {
            return pose(&keys[0]);
        }
        if time >= keys[last].time {
            return pose(&keys[last]);
        }
        let segment = keys.partition_point(|key| key.time <= time) - 1;
        let p1 = &keys[segment];
        let p2 = &keys[segment + 1];
        // The ends are extended by reflecting their neighbor, so the first and last segments have tangents too; a
        // reflected key lies as far away as the real one, so its knot is the mirrored knot.
        let p0 = if segment == 0 { reflect(p2, p1) } else { keys[segment - 1] };
        let p3 = if segment + 2 > last { reflect(p1, p2) } else { keys[segment + 2] };
        let t1 = self.knots[segment];
        let t2 = self.knots[segment + 1];
        let t0 = if segment == 0 { 2.0 * t1 - t2 } else { self.knots[segment - 1] };
        let t3 = if segment + 2 > last { 2.0 * t2 - t1 } else { self.knots[segment + 2] };
        // Monotone cubic Hermite from time to the spline parameter.
        let h = p2.time - p1.time;
        let s = (time - p1.time) / h;
        let (s2, s3) = (s * s, s * s * s);
        let t = (2.0 * s3 - 3.0 * s2 + 1.0) * t1
            + (s3 - 2.0 * s2 + s) * h * self.slopes[segment]
            + (-2.0 * s3 + 3.0 * s2) * t2
            + (s3 - s2) * h * self.slopes[segment + 1];
        let (c0, c1, c2, c3) = (channels(&p0), channels(p1), channels(p2), channels(&p3));
        let mut out = [0.0; 6];
        for channel in 0..6 {
            out[channel] = catmull_rom(c0[channel], c1[channel], c2[channel], c3[channel], t0, t1, t2, t3, t);
        }
        CameraPose {
            position: [out[0], out[1], out[2]],
            yaw: out[3].rem_euclid(360.0),
            pitch: out[4].clamp(-90.0, 90.0),
            fov: out[5].clamp(1.0, 170.0),
        }
    }
}

fn channels(key: &Keyframe) -> [f64; 6] {
    [key.position[0], key.position[1], key.position[2], key.yaw, key.pitch, key.fov]
}

/// Fritsch-Butland slopes of knot over time: positive everywhere (knots strictly increase), so the cubic between
/// two keys is monotone, and C1 across keys.
fn timing_slopes(keys: &[Keyframe], knots: &[f64]) -> Vec<f64> {
    let count = keys.len();
    if count < 2 {
        return vec![0.0; count];
    }
    let widths: Vec<f64> = keys.windows(2).map(|pair| pair[1].time - pair[0].time).collect();
    let secants: Vec<f64> = (0..count - 1).map(|index| (knots[index + 1] - knots[index]) / widths[index]).collect();
    let mut slopes = vec![0.0; count];
    slopes[0] = secants[0];
    slopes[count - 1] = secants[count - 2];
    for index in 1..count - 1 {
        let (before, after) = (secants[index - 1], secants[index]);
        let (h0, h1) = (widths[index - 1], widths[index]);
        let w1 = 2.0 * h1 + h0;
        let w2 = h1 + 2.0 * h0;
        slopes[index] = (w1 + w2) / (w1 / before + w2 / after);
    }
    slopes
}

fn pose(key: &Keyframe) -> CameraPose {
    CameraPose { position: key.position, yaw: key.yaw.rem_euclid(360.0), pitch: key.pitch, fov: key.fov }
}

/// `about` mirrored through `center`, a phantom key beyond the end of the path.
fn reflect(about: &Keyframe, center: &Keyframe) -> Keyframe {
    let mirror = |a: f64, c: f64| 2.0 * c - a;
    Keyframe {
        time: mirror(about.time, center.time),
        position: [
            mirror(about.position[0], center.position[0]),
            mirror(about.position[1], center.position[1]),
            mirror(about.position[2], center.position[2]),
        ],
        yaw: mirror(about.yaw, center.yaw),
        pitch: mirror(about.pitch, center.pitch),
        fov: mirror(about.fov, center.fov),
    }
}

/// The next knot: the previous one plus the square root of the distance, with angles weighted in as metres at a
/// degree per 10 cm so a camera that only turns still gets distinct knots.
fn knot(previous: f64, a: &[f64; 6], b: &[f64; 6]) -> f64 {
    let mut squared = 0.0;
    for channel in 0..3 {
        squared += (b[channel] - a[channel]).powi(2);
    }
    for channel in 3..6 {
        squared += ((b[channel] - a[channel]) * 0.1).powi(2);
    }
    previous + squared.sqrt().sqrt().max(1e-6)
}

/// Barry and Goldman's pyramidal form of the Catmull-Rom spline between p1 (at t1) and p2 (at t2).
#[allow(clippy::too_many_arguments)]
fn catmull_rom(p0: f64, p1: f64, p2: f64, p3: f64, t0: f64, t1: f64, t2: f64, t3: f64, t: f64) -> f64 {
    let a1 = (t1 - t) / (t1 - t0) * p0 + (t - t0) / (t1 - t0) * p1;
    let a2 = (t2 - t) / (t2 - t1) * p1 + (t - t1) / (t2 - t1) * p2;
    let a3 = (t3 - t) / (t3 - t2) * p2 + (t - t2) / (t3 - t2) * p3;
    let b1 = (t2 - t) / (t2 - t0) * a1 + (t - t0) / (t2 - t0) * a2;
    let b2 = (t3 - t) / (t3 - t1) * a2 + (t - t1) / (t3 - t1) * a3;
    (t2 - t) / (t2 - t1) * b1 + (t - t1) / (t2 - t1) * b2
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key(time: f64, x: f64, yaw: f64) -> Keyframe {
        Keyframe { time, position: [x, 64.0, 0.0], yaw, pitch: 10.0, fov: 70.0 }
    }

    #[test]
    fn the_path_passes_through_every_keyframe() {
        let path = CameraPath::new(vec![key(0.0, 0.0, 0.0), key(1.0, 10.0, 45.0), key(3.0, 12.0, 90.0), key(4.0, 30.0, 10.0)]).unwrap();
        for key in path.keys().to_vec() {
            let pose = path.sample(key.time);
            assert!((pose.position[0] - key.position[0]).abs() < 1e-9, "{pose:?} at {}", key.time);
            assert!((pose.yaw - key.yaw.rem_euclid(360.0)).abs() < 1e-9);
        }
    }

    #[test]
    fn yaw_turns_the_short_way_across_180() {
        let path = CameraPath::new(vec![key(0.0, 0.0, 170.0), key(1.0, 1.0, -170.0)]).unwrap();
        let middle = path.sample(0.5).yaw;
        assert!((middle - 180.0).abs() < 1.0, "turned through {middle}");
    }

    #[test]
    fn motion_is_continuous_across_keyframes() {
        let path = CameraPath::new(vec![key(0.0, 0.0, 0.0), key(1.0, 10.0, 0.0), key(2.0, 11.0, 0.0), key(3.0, 30.0, 0.0)]).unwrap();
        let step = 1e-4;
        let velocity = |t: f64| (path.sample(t + step).position[0] - path.sample(t - step).position[0]) / (2.0 * step);
        // C1 at the inner keys: the velocity just before matches just after.
        for knot in [1.0, 2.0] {
            let before = velocity(knot - 0.002);
            let after = velocity(knot + 0.002);
            assert!((before - after).abs() < 0.5, "velocity jumps at {knot}: {before} vs {after}");
        }
    }

    #[test]
    fn uneven_spacing_does_not_overshoot() {
        // A long leg then a short one: the uniform spline overshoots the short leg's end; centripetal does not.
        let path = CameraPath::new(vec![key(0.0, 0.0, 0.0), key(1.0, 100.0, 0.0), key(2.0, 101.0, 0.0)]).unwrap();
        for step in 0..=1000 {
            let x = path.sample(1.0 + step as f64 / 1000.0).position[0];
            assert!((99.999..=101.001).contains(&x), "x {x}");
        }
    }

    #[test]
    fn duplicate_times_are_refused() {
        assert!(CameraPath::new(vec![key(1.0, 0.0, 0.0), key(1.0, 1.0, 0.0)]).is_err());
        assert!(CameraPath::new(Vec::new()).is_err());
    }
}
