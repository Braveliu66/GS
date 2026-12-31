use crate::model::*;
use anyhow::{Context, Result, bail, ensure};
use axum::extract::Multipart;
use image::{
    DynamicImage, ImageDecoder, ImageFormat, ImageReader, Limits, codecs::jpeg::JpegEncoder,
    metadata::Orientation,
};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, File},
    io::{BufReader, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
};
use tempfile::TempDir;
use tokio::io::AsyncWriteExt;
use zip::ZipArchive;

const MIB: u64 = 1024 * 1024;
pub const MAX_BODY: usize = 2048 * 1024 * 1024;
const MAX_PHOTO: u64 = 64 * MIB;
const MAX_FILES: usize = 1500;
const MAX_MANIFEST: u64 = 4 * MIB;
const SPACE_MARGIN: u64 = 256 * MIB;
struct Upload {
    path: PathBuf,
    name: String,
    role: Role,
}
pub struct Form {
    temp: TempDir,
    files: Vec<Upload>,
    name: String,
    mode: Mode,
    preset: Option<Preset>,
    mask_mode: Option<MaskMode>,
}
pub fn prepare_mobile(dir: TempDir) -> Result<Prepared> {
    let path = dir.path().join("mobile.zip");
    prepare(
        Form {
            temp: dir,
            files: vec![Upload {
                path,
                name: "mobile.zip".into(),
                role: Role::Normal,
            }],
            name: String::new(),
            mode: Mode::default(),
            preset: Some(Preset::Standard),
            mask_mode: None,
        },
        None,
    )
}
pub struct Prepared {
    pub project: Project,
    pub preset: Preset,
    pub base_count: usize,
    temp: TempDir,
    batch: String,
}
impl Prepared {
    // Validation and decoding finish in quarantine. Publish a batch with one filesystem rename.
    pub fn install(&self, home: &Path) -> Result<()> {
        let dst = self.project.dir(home).join("sources");
        fs::create_dir_all(&dst)?;
        fs::rename(self.temp.path().join("ready"), dst.join(&self.batch))?;
        Ok(())
    }
}
fn space(path: &Path, want: u64) -> Result<()> {
    ensure!(
        fs2::available_space(path)? >= want + SPACE_MARGIN,
        "作品库磁盘空间不足，请先释放空间"
    );
    Ok(())
}
fn label(name: &str) -> String {
    name.trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(100)
        .collect()
}
fn is_zip(s: &str) -> bool {
    s.to_ascii_lowercase().ends_with(".zip")
}
pub async fn receive(home: &Path, mut multipart: Multipart) -> Result<Form> {
    let temp = tempfile::Builder::new()
        .prefix("import-")
        .tempdir_in(home)?;
    let mut form = Form {
        temp,
        files: vec![],
        name: String::new(),
        mode: Mode::default(),
        preset: None,
        mask_mode: None,
    };
    while let Some(mut f) = multipart
        .next_field()
        .await
        .context("读取上传失败，请检查文件和包大小")?
    {
        let key = f.name().unwrap_or("").to_string();
        match key.as_str() {
            "files" | "detail_files" => {
                ensure!(
                    form.files.len() < MAX_FILES,
                    "单次最多导入 {MAX_FILES} 个文件"
                );
                let role = if key == "files" {
                    Role::Normal
                } else {
                    Role::Detail
                };
                let name = label(
                    f.file_name()
                        .unwrap_or("照片")
                        .rsplit(['\\', '/'])
                        .next()
                        .unwrap_or_default(),
                );
                let path = form.temp.path().join(uid());
                let limit = if is_zip(&name) {
                    MAX_BODY as u64
                } else {
                    MAX_PHOTO
                };
                let mut file = tokio::fs::File::create(&path).await?;
                let mut n = 0;
                let mut check_at = 0;
                while let Some(bytes) = f.chunk().await.context("上传中断或超过 2 GiB")? {
                    n += bytes.len() as u64;
                    ensure!(n <= limit, "文件过大，单张照片上限为 64 MiB");
                    if n >= check_at {
                        space(home, 16 * MIB)?;
                        check_at = n + 16 * MIB;
                    }
                    file.write_all(&bytes).await?;
                }
                file.flush().await?;
                ensure!(n > 0, "文件为空");
                form.files.push(Upload { path, name, role });
            }
            "name" | "mode" | "preset" | "mask_mode" => {
                let mut bytes = vec![];
                while let Some(chunk) = f.chunk().await? {
                    ensure!(bytes.len() + chunk.len() <= 1024, "表单字段过长");
                    bytes.extend_from_slice(&chunk);
                }
                let text = std::str::from_utf8(&bytes)?;
                match key.as_str() {
                    "name" => form.name = label(text),
                    "mask_mode" => {
                        form.mask_mode = Some(
                            MaskMode::deserialize(serde_json::Value::from(text))
                                .context("背景处理模式无效")?,
                        )
                    }
                    "mode" => {
                        form.mode = Mode::deserialize(serde_json::Value::from(text))
                            .context("拍摄模式无效")?
                    }
                    _ => {
                        form.preset = Some(
                            Preset::deserialize(serde_json::Value::from(text))
                                .context("重建档位无效")?,
                        )
                    }
                }
            }
            _ => bail!("未知的上传字段"),
        }
    }
    ensure!(!form.files.is_empty(), "请选择照片或拾景 ZIP 包");
    Ok(form)
}

#[derive(Deserialize)]
struct Manifest {
    schema_version: u32,
    name: String,
    mode: Mode,
    images: Vec<Entry>,
}
#[derive(Deserialize)]
struct Entry {
    path: String,
    role: Role,
    sha256: Option<String>,
    bytes: Option<u64>,
}

// ZIP v1 uses a single disk and a small central directory. Check the entry count before
// parsing. Some ZIP libraries merge duplicate names when constructing their name index.
fn zip_count(file: &mut File) -> Result<usize> {
    let len = file.metadata()?.len();
    let start = len.saturating_sub(65557);
    file.seek(SeekFrom::Start(start))?;
    let mut tail = vec![];
    file.read_to_end(&mut tail)?;
    file.rewind()?;
    let end = tail
        .windows(22)
        .enumerate()
        .rev()
        .find(|(i, w)| {
            w[..4] == *b"PK\x05\x06"
                && i + 22 + u16::from_le_bytes([w[20], w[21]]) as usize == tail.len()
        })
        .context("ZIP 目录损坏")?
        .1;
    let count = u16::from_le_bytes([end[10], end[11]]) as usize;
    let dir_size = u32::from_le_bytes(end[12..16].try_into()?);
    ensure!(
        end[4..8] == [0; 4]
            && end[8..10] == end[10..12]
            && (2..=MAX_FILES + 2).contains(&count)
            && dir_size <= 8 * 1024 * 1024,
        "不支持分卷、ZIP64 或超大目录"
    );
    Ok(count)
}
fn read_limited(reader: impl Read, max: u64) -> Result<Vec<u8>> {
    let mut data = vec![];
    reader.take(max + 1).read_to_end(&mut data)?;
    ensure!(
        !data.is_empty() && data.len() as u64 <= max,
        "文件为空或超出上限"
    );
    Ok(data)
}
fn photo_path(s: &str) -> bool {
    s.strip_prefix("images/").is_some_and(|n| {
        !n.is_empty()
            && n.len() <= 255
            && !n.contains(['\\', '/', ':', '\0'])
            && !n.starts_with('.')
            && n.rsplit_once('.').is_some_and(|(_, e)| {
                matches!(e.to_ascii_lowercase().as_str(), "jpg" | "jpeg" | "png")
            })
    })
}
struct Batch {
    dir: PathBuf,
    id: String,
    hashes: HashSet<String>,
    total: u64,
    seen: usize,
    mode: Option<Mode>,
}
impl Batch {
    fn archive(&mut self, p: &mut Project, upload: &Upload) -> Result<()> {
        ensure!(upload.role == Role::Normal, "特写请直接选择照片");
        let mut file = File::open(&upload.path)?;
        let count = zip_count(&mut file)?;
        let mut zip = ZipArchive::new(BufReader::new(file)).context("ZIP 包损坏或格式不受支持")?;
        ensure!(zip.len() == count, "压缩包内存在重复名称");
        let mut names = HashSet::new();
        for i in 0..zip.len() {
            let f = zip.by_index_raw(i)?;
            let n = f.name();
            ensure!(
                f.enclosed_name().is_some()
                    && !f.is_symlink()
                    && names.insert(n.to_lowercase())
                    && (n == "manifest.json" || n == "images/" || photo_path(n)),
                "压缩包包含非法路径、重复项或无关文件"
            );
            ensure!(f.size() <= MAX_PHOTO, "单张照片过大");
        }
        let raw = read_limited(
            zip.by_name("manifest.json")
                .context("请使用拾景导出的 ZIP 包，普通压缩包请先解压后导入照片")?,
            MAX_MANIFEST,
        )?;
        let m: Manifest = serde_json::from_slice(&raw).context("无法解析手机项目清单")?;
        ensure!(
            m.schema_version == 1 && !m.images.is_empty() && m.images.len() <= MAX_FILES,
            "仅接受有照片的 v1 项目"
        );
        ensure!(
            self.mode.is_none_or(|mode| mode == m.mode),
            "手机项目模式与当前作品不一致"
        );
        self.mode = Some(m.mode);
        p.mode = m.mode;
        if p.images.is_empty()
            && (p.name.is_empty() || p.name == upload.name[..upload.name.len() - 4])
        {
            p.name = label(&m.name);
        }
        let mut paths = HashSet::new();
        for e in m.images {
            ensure!(
                photo_path(&e.path) && paths.insert(e.path.to_lowercase()),
                "清单内有非法或重复照片路径"
            );
            let file = zip.by_name(&e.path).context("清单里的照片缺失")?;
            let data = read_limited(file, MAX_PHOTO)?;
            ensure!(
                e.bytes.is_none_or(|n| n == data.len() as u64),
                "照片长度与清单不符"
            );
            self.photo(p, &data, label(&e.path[7..]), e.role, e.sha256.as_deref())?;
        }
        ensure!(
            paths.len() == names.len() - 1 - usize::from(names.contains("images/")),
            "包内有清单未列出的照片"
        );
        fs::write(self.dir.join(format!("manifest-{}.json", uid())), raw)?;
        Ok(())
    }
    fn photo(
        &mut self,
        p: &mut Project,
        data: &[u8],
        name: String,
        role: Role,
        expected: Option<&str>,
    ) -> Result<()> {
        self.total += data.len() as u64;
        self.seen += 1;
        ensure!(
            self.total <= MAX_BODY as u64 && self.seen <= MAX_FILES,
            "单次解压后最多 2 GiB、{MAX_FILES} 张照片"
        );
        let sha256 = format!("{:x}", Sha256::digest(data));
        ensure!(
            expected.is_none_or(|s| s.eq_ignore_ascii_case(&sha256)),
            "{name} 的 SHA-256 校验失败，请重新导出"
        );
        if !self.hashes.insert(sha256.clone()) {
            return Ok(());
        }
        ensure!(
            p.images.len() < MAX_FILES,
            "每个作品最多 {MAX_FILES} 张照片"
        );
        let mut reader = ImageReader::new(std::io::Cursor::new(data)).with_guessed_format()?;
        let format = reader.format();
        ensure!(
            matches!(format, Some(ImageFormat::Jpeg | ImageFormat::Png)),
            "仅支持 JPEG、PNG 照片"
        );
        let mut limits = Limits::default();
        limits.max_image_width = Some(16000);
        limits.max_image_height = Some(16000);
        limits.max_alloc = Some(512 * MIB);
        reader.limits(limits);
        let mut decoder = reader.into_decoder()?;
        let (w, h) = decoder.dimensions();
        ensure!(
            u64::from(w) * u64::from(h) <= 108_000_000 && decoder.total_bytes() <= 512 * MIB,
            "图片像素过多"
        );
        let orientation = decoder.orientation()?;
        space(&self.dir, data.len() as u64 + MIB)?;
        let mut image =
            DynamicImage::from_decoder(decoder).with_context(|| format!("无法解码 {name}"))?;
        image.apply_orientation(orientation);
        let id = uid();
        let dir = self.dir.join(&id);
        fs::create_dir(&dir)?;
        let original = if format == Some(ImageFormat::Jpeg) {
            "original.jpg"
        } else {
            "original.png"
        };
        fs::write(dir.join(original), data)?;
        let corrected =
            orientation != Orientation::NoTransforms || format != Some(ImageFormat::Jpeg);
        if corrected {
            encode(&image, &dir.join("work.jpg"), 96)?;
        }
        encode(&image.thumbnail(448, 448), &dir.join("thumb.jpg"), 85)?;
        let url = format!("/api/projects/{}/photos/{id}", p.id);
        p.images.push(Photo {
            id,
            batch: self.id.clone(),
            name,
            file_name: format!("{:06}.jpg", p.images.len() + 1),
            url: format!("{url}/{original}"),
            thumb_url: format!("{url}/thumb.jpg"),
            role,
            sha256,
            bytes: data.len() as u64,
            width: image.width(),
            height: image.height(),
            original: original.into(),
            corrected,
        });
        Ok(())
    }
}
fn encode(img: &DynamicImage, path: &Path, quality: u8) -> Result<()> {
    let mut file = File::create(path)?;
    JpegEncoder::new_with_quality(&mut file, quality).encode_image(&img.to_rgb8())?;
    Ok(())
}
pub fn prepare(form: Form, project: Option<Project>) -> Result<Prepared> {
    let mode = project.as_ref().map(|p| p.mode);
    let mut p = project.unwrap_or_else(|| Project::new(uid(), form.name, form.mode));
    p.mask_mode = form.mask_mode.unwrap_or(p.mask_mode);
    let base_count = p.images.len();
    let dir = form.temp.path().join("ready");
    fs::create_dir(&dir)?;
    let mut batch = Batch {
        dir,
        id: uid(),
        hashes: p.images.iter().map(|i| i.sha256.clone()).collect(),
        total: 0,
        seen: 0,
        mode,
    };
    for f in form.files {
        if is_zip(&f.name) {
            batch.archive(&mut p, &f)?;
        } else {
            batch.photo(
                &mut p,
                &read_limited(File::open(f.path)?, MAX_PHOTO)?,
                f.name,
                f.role,
                None,
            )?;
        }
    }
    ensure!(
        p.images.len() > base_count,
        "没有新照片，同一张原片只导入一次"
    );
    if p.name.is_empty() {
        p.name = "未命名作品".into();
    }
    Ok(Prepared {
        preset: form.preset.unwrap_or(p.preset),
        project: p,
        batch: batch.id,
        base_count,
        temp: form.temp,
    })
}
