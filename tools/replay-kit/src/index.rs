//! The timeline of an Alkaline replay (`.akr`, see `ReplayFormat.java`): header, block times and markers.
//!
//! Only the uncompressed parts are read: the header, the index and trailer of a finished recording, or the block
//! headers of one cut short. No record is inflated and no Minecraft packet is understood here; the Java client is
//! the only side that replays the game.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

const HEADER_MAGIC: u32 = 0x414B_5250; // "AKRP"
const INDEX_MAGIC: u32 = 0x414B_5249; // "AKRI"
const TRAILER_MAGIC: u32 = 0x414B_5245; // "AKRE"
const VERSION: u16 = 1;
const BLOCK_HEADER_BYTES: u64 = 24;
const TRAILER_BYTES: u64 = 12;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Block {
    pub offset: u64,
    pub first_micros: u64,
    pub last_micros: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Marker {
    pub micros: u64,
    pub label: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReplayIndex {
    pub protocol: u16,
    pub start_epoch_millis: u64,
    pub server: String,
    pub player: String,
    pub blocks: Vec<Block>,
    /// Markers of a finished recording; a recording cut short keeps its markers inside compressed blocks, which
    /// this reader does not open, so the list is empty then.
    pub markers: Vec<Marker>,
    /// Whether the writer closed the file (it has an index).
    pub finished: bool,
}

impl ReplayIndex {
    pub fn duration_micros(&self) -> u64 {
        self.blocks.last().map_or(0, |block| block.last_micros)
    }

    pub fn open(path: &Path) -> io::Result<ReplayIndex> {
        let mut file = File::open(path)?;
        Self::read(&mut file)
    }

    pub fn read<R: Read + Seek>(input: &mut R) -> io::Result<ReplayIndex> {
        input.seek(SeekFrom::Start(0))?;
        if read_u32(input)? != HEADER_MAGIC {
            return Err(invalid("not an Alkaline replay"));
        }
        let version = read_u16(input)?;
        if version != VERSION {
            return Err(invalid(&format!("replay version {version} is not supported")));
        }
        let protocol = read_u16(input)?;
        let start_epoch_millis = read_u64(input)?;
        let server = read_string(input)?;
        let player = read_string(input)?;
        let first_block = input.stream_position()?;
        let length = input.seek(SeekFrom::End(0))?;
        let mut index = ReplayIndex {
            protocol,
            start_epoch_millis,
            server,
            player,
            blocks: Vec::new(),
            markers: Vec::new(),
            finished: false,
        };
        if !index.read_footer(input, length)? {
            index.blocks = scan_blocks(input, first_block, length)?;
        }
        Ok(index)
    }

    fn read_footer<R: Read + Seek>(&mut self, input: &mut R, length: u64) -> io::Result<bool> {
        if length < TRAILER_BYTES {
            return Ok(false);
        }
        input.seek(SeekFrom::Start(length - TRAILER_BYTES))?;
        let index_offset = read_u64(input)?;
        if read_u32(input)? != TRAILER_MAGIC || index_offset >= length {
            return Ok(false);
        }
        input.seek(SeekFrom::Start(index_offset))?;
        if read_u32(input)? != INDEX_MAGIC {
            return Ok(false);
        }
        let count = read_u32(input)? as usize;
        let mut blocks = Vec::with_capacity(count.min(1 << 20));
        for _ in 0..count {
            blocks.push(Block {
                offset: read_u64(input)?,
                first_micros: read_u64(input)?,
                last_micros: read_u64(input)?,
            });
        }
        let markers = read_u32(input)? as usize;
        let mut list = Vec::with_capacity(markers.min(1 << 16));
        for _ in 0..markers {
            let micros = read_u64(input)?;
            list.push(Marker { micros, label: read_string(input)? });
        }
        self.blocks = blocks;
        self.markers = list;
        self.finished = true;
        Ok(true)
    }
}

/// The complete blocks of a recording without an index, in file order.
fn scan_blocks<R: Read + Seek>(input: &mut R, from: u64, length: u64) -> io::Result<Vec<Block>> {
    let mut blocks = Vec::new();
    let mut at = from;
    while at + BLOCK_HEADER_BYTES <= length {
        input.seek(SeekFrom::Start(at))?;
        let compressed = read_u32(input)? as u64;
        let _raw = read_u32(input)?;
        let first_micros = read_u64(input)?;
        let last_micros = read_u64(input)?;
        let end = at + BLOCK_HEADER_BYTES + compressed;
        if end > length {
            break; // the block being written when the recording stopped
        }
        blocks.push(Block { offset: at, first_micros, last_micros });
        at = end;
    }
    Ok(blocks)
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message.to_string())
}

fn read_u16<R: Read>(input: &mut R) -> io::Result<u16> {
    let mut bytes = [0u8; 2];
    input.read_exact(&mut bytes)?;
    Ok(u16::from_be_bytes(bytes))
}

fn read_u32<R: Read>(input: &mut R) -> io::Result<u32> {
    let mut bytes = [0u8; 4];
    input.read_exact(&mut bytes)?;
    Ok(u32::from_be_bytes(bytes))
}

fn read_u64<R: Read>(input: &mut R) -> io::Result<u64> {
    let mut bytes = [0u8; 8];
    input.read_exact(&mut bytes)?;
    Ok(u64::from_be_bytes(bytes))
}

fn read_string<R: Read>(input: &mut R) -> io::Result<String> {
    let length = read_u16(input)? as usize;
    let mut bytes = vec![0u8; length];
    input.read_exact(&mut bytes)?;
    String::from_utf8(bytes).map_err(|_| invalid("a replay string is not UTF-8"))
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use std::io::Cursor;

    /// A replay as `ReplayWriter` lays it out, with `blocks` (offset filled in) of `payload` bytes each.
    pub(crate) fn synthetic(blocks: &[(u64, u64)], payload: usize, markers: &[(u64, &str)], finished: bool) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&HEADER_MAGIC.to_be_bytes());
        out.extend_from_slice(&VERSION.to_be_bytes());
        out.extend_from_slice(&47u16.to_be_bytes());
        out.extend_from_slice(&1_700_000_000_000u64.to_be_bytes());
        for text in ["mc.example.net", "Steve"] {
            out.extend_from_slice(&(text.len() as u16).to_be_bytes());
            out.extend_from_slice(text.as_bytes());
        }
        let mut offsets = Vec::new();
        for &(first, last) in blocks {
            offsets.push(out.len() as u64);
            out.extend_from_slice(&(payload as u32).to_be_bytes());
            out.extend_from_slice(&(payload as u32 * 3).to_be_bytes());
            out.extend_from_slice(&first.to_be_bytes());
            out.extend_from_slice(&last.to_be_bytes());
            out.extend(std::iter::repeat_n(0xA5u8, payload));
        }
        if finished {
            let index_offset = out.len() as u64;
            out.extend_from_slice(&INDEX_MAGIC.to_be_bytes());
            out.extend_from_slice(&(blocks.len() as u32).to_be_bytes());
            for (offset, &(first, last)) in offsets.iter().zip(blocks) {
                out.extend_from_slice(&offset.to_be_bytes());
                out.extend_from_slice(&first.to_be_bytes());
                out.extend_from_slice(&last.to_be_bytes());
            }
            out.extend_from_slice(&(markers.len() as u32).to_be_bytes());
            for &(micros, label) in markers {
                out.extend_from_slice(&micros.to_be_bytes());
                out.extend_from_slice(&(label.len() as u16).to_be_bytes());
                out.extend_from_slice(label.as_bytes());
            }
            out.extend_from_slice(&index_offset.to_be_bytes());
            out.extend_from_slice(&TRAILER_MAGIC.to_be_bytes());
        }
        out
    }

    #[test]
    fn a_finished_recording_reads_its_index() {
        let bytes = synthetic(&[(0, 4_990_000), (5_000_000, 9_990_000)], 100, &[(7_000_000, "clutch")], true);
        let index = ReplayIndex::read(&mut Cursor::new(bytes)).unwrap();
        assert!(index.finished);
        assert_eq!(index.server, "mc.example.net");
        assert_eq!(index.player, "Steve");
        assert_eq!(index.protocol, 47);
        assert_eq!(index.blocks.len(), 2);
        assert_eq!(index.duration_micros(), 9_990_000);
        assert_eq!(index.markers, vec![Marker { micros: 7_000_000, label: "clutch".into() }]);
    }

    #[test]
    fn a_recording_cut_short_keeps_its_complete_blocks() {
        let mut bytes = synthetic(&[(0, 4_990_000), (5_000_000, 9_990_000), (10_000_000, 12_000_000)], 100, &[], false);
        bytes.truncate(bytes.len() - 40); // half of the last block
        let index = ReplayIndex::read(&mut Cursor::new(bytes)).unwrap();
        assert!(!index.finished);
        assert_eq!(index.blocks.len(), 2);
        assert_eq!(index.duration_micros(), 9_990_000);
    }

    #[test]
    fn other_files_are_refused() {
        assert!(ReplayIndex::read(&mut Cursor::new(b"PK\x03\x04 not a replay".to_vec())).is_err());
    }
}
