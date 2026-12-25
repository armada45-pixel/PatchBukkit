use crate::wit::pumpkin::plugin::common::{NbtEntry, NbtTag, NbtTree};

const TAG_END: u8 = 0;
const TAG_BYTE: u8 = 1;
const TAG_SHORT: u8 = 2;
const TAG_INT: u8 = 3;
const TAG_LONG: u8 = 4;
const TAG_FLOAT: u8 = 5;
const TAG_DOUBLE: u8 = 6;
const TAG_BYTE_ARRAY: u8 = 7;
const TAG_STRING: u8 = 8;
const TAG_LIST: u8 = 9;
const TAG_COMPOUND: u8 = 10;
const TAG_INT_ARRAY: u8 = 11;
const TAG_LONG_ARRAY: u8 = 12;

const MAX_DEPTH: usize = 512;
const MAX_NODES: usize = 65_536;

fn tag_id(tag: &NbtTag) -> u8 {
    match tag {
        NbtTag::Byte(_) => TAG_BYTE,
        NbtTag::Short(_) => TAG_SHORT,
        NbtTag::Int(_) => TAG_INT,
        NbtTag::Long(_) => TAG_LONG,
        NbtTag::Float(_) => TAG_FLOAT,
        NbtTag::Double(_) => TAG_DOUBLE,
        NbtTag::ByteArray(_) => TAG_BYTE_ARRAY,
        NbtTag::StringTag(_) => TAG_STRING,
        NbtTag::ListTag(_) => TAG_LIST,
        NbtTag::Compound(_) => TAG_COMPOUND,
        NbtTag::IntArray(_) => TAG_INT_ARRAY,
        NbtTag::LongArray(_) => TAG_LONG_ARRAY,
    }
}

fn write_string(out: &mut Vec<u8>, value: &str) -> Option<()> {
    let bytes = simd_cesu8::mutf8::encode(value);
    let len = u16::try_from(bytes.len()).ok()?;
    out.extend_from_slice(&len.to_be_bytes());
    out.extend_from_slice(&bytes);
    Some(())
}

fn write_len(out: &mut Vec<u8>, len: usize) -> Option<()> {
    out.extend_from_slice(&i32::try_from(len).ok()?.to_be_bytes());
    Some(())
}

/// The element inside a list wrapper `{"": element}`.
fn wrapped_element(tag: &NbtTag) -> Option<u32> {
    match tag {
        NbtTag::Compound(entries) => match entries.as_slice() {
            [entry] if entry.key.is_empty() => Some(entry.value),
            _ => None,
        },
        _ => None,
    }
}

fn write_payload(tree: &NbtTree, index: u32, out: &mut Vec<u8>, depth: usize) -> Option<()> {
    if depth > MAX_DEPTH {
        return None;
    }
    match tree.tags.get(index as usize)? {
        NbtTag::Byte(v) => out.extend_from_slice(&v.to_be_bytes()),
        NbtTag::Short(v) => out.extend_from_slice(&v.to_be_bytes()),
        NbtTag::Int(v) => out.extend_from_slice(&v.to_be_bytes()),
        NbtTag::Long(v) => out.extend_from_slice(&v.to_be_bytes()),
        NbtTag::Float(v) => out.extend_from_slice(&v.to_be_bytes()),
        NbtTag::Double(v) => out.extend_from_slice(&v.to_be_bytes()),
        NbtTag::ByteArray(v) => {
            write_len(out, v.len())?;
            out.extend(v.iter().map(|b| b.to_be_bytes()[0]));
        }
        NbtTag::StringTag(v) => write_string(out, v)?,
        NbtTag::ListTag(items) => {
            let mut ids = Vec::with_capacity(items.len());
            for item in items {
                ids.push(tag_id(tree.tags.get(*item as usize)?));
            }
            let first = ids.first().copied().unwrap_or(TAG_END);
            // Minecraft writes a mixed list as compounds, with the other elements wrapped as {"": element}.
            let element_id = if ids.iter().all(|id| *id == first) {
                first
            } else {
                TAG_COMPOUND
            };
            out.push(element_id);
            write_len(out, items.len())?;
            for (item, id) in items.iter().zip(ids) {
                let wrap = element_id == TAG_COMPOUND
                    && (id != TAG_COMPOUND
                        || wrapped_element(tree.tags.get(*item as usize)?).is_some());
                if wrap {
                    out.push(id);
                    write_string(out, "")?;
                }
                write_payload(tree, *item, out, depth + 1)?;
                if wrap {
                    out.push(TAG_END);
                }
            }
        }
        NbtTag::Compound(entries) => {
            for entry in entries {
                out.push(tag_id(tree.tags.get(entry.value as usize)?));
                write_string(out, &entry.key)?;
                write_payload(tree, entry.value, out, depth + 1)?;
            }
            out.push(TAG_END);
        }
        NbtTag::IntArray(v) => {
            write_len(out, v.len())?;
            for value in v {
                out.extend_from_slice(&value.to_be_bytes());
            }
        }
        NbtTag::LongArray(v) => {
            write_len(out, v.len())?;
            for value in v {
                out.extend_from_slice(&value.to_be_bytes());
            }
        }
    }
    Some(())
}

pub fn tree_to_bytes(tree: &NbtTree) -> Option<Vec<u8>> {
    if !matches!(tree.tags.get(tree.root as usize)?, NbtTag::Compound(_)) {
        return None;
    }
    let mut out = vec![TAG_COMPOUND];
    write_string(&mut out, "")?;
    write_payload(tree, tree.root, &mut out, 0)?;
    Some(out)
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
    tags: Vec<NbtTag>,
}

impl Reader<'_> {
    fn take(&mut self, len: usize) -> Option<&[u8]> {
        let end = self.pos.checked_add(len)?;
        let slice = self.data.get(self.pos..end)?;
        self.pos = end;
        Some(slice)
    }

    fn array<const N: usize>(&mut self) -> Option<[u8; N]> {
        self.take(N)?.try_into().ok()
    }

    fn u8(&mut self) -> Option<u8> {
        Some(self.array::<1>()?[0])
    }

    fn len(&mut self) -> Option<usize> {
        let len = usize::try_from(i32::from_be_bytes(self.array()?)).ok()?;
        (len <= self.data.len()).then_some(len)
    }

    fn string(&mut self) -> Option<String> {
        let len = usize::from(u16::from_be_bytes(self.array()?));
        let bytes = self.take(len)?;
        Some(simd_cesu8::mutf8::decode(bytes).ok()?.into_owned())
    }

    fn push(&mut self, tag: NbtTag) -> Option<u32> {
        if self.tags.len() >= MAX_NODES {
            return None;
        }
        self.tags.push(tag);
        u32::try_from(self.tags.len() - 1).ok()
    }

    fn payload(&mut self, id: u8, depth: usize) -> Option<u32> {
        if depth > MAX_DEPTH {
            return None;
        }
        let tag = match id {
            TAG_BYTE => NbtTag::Byte(i8::from_be_bytes(self.array()?)),
            TAG_SHORT => NbtTag::Short(i16::from_be_bytes(self.array()?)),
            TAG_INT => NbtTag::Int(i32::from_be_bytes(self.array()?)),
            TAG_LONG => NbtTag::Long(i64::from_be_bytes(self.array()?)),
            TAG_FLOAT => NbtTag::Float(f32::from_be_bytes(self.array()?)),
            TAG_DOUBLE => NbtTag::Double(f64::from_be_bytes(self.array()?)),
            TAG_BYTE_ARRAY => {
                let len = self.len()?;
                NbtTag::ByteArray(self.take(len)?.iter().map(|b| *b as i8).collect())
            }
            TAG_STRING => NbtTag::StringTag(self.string()?),
            TAG_LIST => {
                let element_id = self.u8()?;
                let len = self.len()?;
                if element_id == TAG_END && len > 0 {
                    return None;
                }
                let mut items = Vec::with_capacity(len);
                for _ in 0..len {
                    let item = self.payload(element_id, depth + 1)?;
                    items.push(wrapped_element(&self.tags[item as usize]).unwrap_or(item));
                }
                NbtTag::ListTag(items)
            }
            TAG_COMPOUND => {
                let mut entries = Vec::new();
                loop {
                    let entry_id = self.u8()?;
                    if entry_id == TAG_END {
                        break;
                    }
                    let key = self.string()?;
                    let value = self.payload(entry_id, depth + 1)?;
                    entries.push(NbtEntry { key, value });
                }
                NbtTag::Compound(entries)
            }
            TAG_INT_ARRAY => {
                let len = self.len()?;
                let mut values = Vec::with_capacity(len);
                for _ in 0..len {
                    values.push(i32::from_be_bytes(self.array()?));
                }
                NbtTag::IntArray(values)
            }
            TAG_LONG_ARRAY => {
                let len = self.len()?;
                let mut values = Vec::with_capacity(len);
                for _ in 0..len {
                    values.push(i64::from_be_bytes(self.array()?));
                }
                NbtTag::LongArray(values)
            }
            _ => return None,
        };
        self.push(tag)
    }
}

pub fn bytes_to_tree(data: &[u8]) -> Option<NbtTree> {
    let mut reader = Reader {
        data,
        pos: 0,
        tags: Vec::new(),
    };
    if reader.u8()? != TAG_COMPOUND {
        return None;
    }
    reader.string()?;
    let root = reader.payload(TAG_COMPOUND, 0)?;
    Some(NbtTree {
        root,
        tags: reader.tags,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mixed_lists_and_emoji_survive_the_round_trip() {
        let tree = NbtTree {
            root: 4,
            tags: vec![
                NbtTag::StringTag(String::new()),
                NbtTag::StringTag("\u{1F600} \u{e01}".to_string()),
                NbtTag::Compound(vec![NbtEntry {
                    key: "text".to_string(),
                    value: 1,
                }]),
                NbtTag::ListTag(vec![0, 2]),
                NbtTag::Compound(vec![NbtEntry {
                    key: "lore".to_string(),
                    value: 3,
                }]),
            ],
        };
        let bytes = tree_to_bytes(&tree).expect("a mixed list can be written");
        // One list of two compounds, the first of them {"": ""}.
        assert_eq!(
            bytes[3..20],
            *b"\x09\x00\x04lore\x0a\x00\x00\x00\x02\x08\x00\x00\x00\x00"
        );
        let back = bytes_to_tree(&bytes).expect("it can be read back");
        let NbtTag::Compound(root) = &back.tags[back.root as usize] else {
            panic!("root")
        };
        let NbtTag::ListTag(lore) = &back.tags[root[0].value as usize] else {
            panic!("lore")
        };
        assert!(matches!(&back.tags[lore[0] as usize], NbtTag::StringTag(s) if s.is_empty()));
        let NbtTag::Compound(line) = &back.tags[lore[1] as usize] else {
            panic!("line")
        };
        assert!(
            matches!(&back.tags[line[0].value as usize], NbtTag::StringTag(s) if s == "\u{1F600} \u{e01}")
        );
        assert_eq!(tree_to_bytes(&back), Some(bytes));
    }
}
