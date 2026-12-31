use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use std::{
    fs::{self, File},
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};
use tempfile::NamedTempFile;
use uuid::Uuid;

pub fn uid() -> String {
    Uuid::new_v4().simple().to_string()
}
pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
pub fn valid_id(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

pub fn save_json(path: &Path, value: &impl Serialize) -> Result<()> {
    let mut tmp = NamedTempFile::new_in(path.parent().context("无父目录")?)?;
    serde_json::to_writer_pretty(&mut tmp, value)?;
    tmp.as_file().sync_all()?;
    tmp.persist(path)?;
    Ok(())
}

#[derive(Copy, Clone, Serialize, Deserialize, Debug, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum Mode {
    #[default]
    Object,
    Space,
}
#[derive(Copy, Clone, Serialize, Deserialize, Debug, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum Preset {
    Quick,
    #[default]
    Standard,
    Quality,
}
#[derive(Copy, Clone, Serialize, Deserialize, Debug, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum Role {
    #[default]
    Normal,
    Detail,
}
#[derive(Copy, Clone, Serialize, Deserialize, Debug, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum MaskMode {
    #[default]
    Auto,
    Off,
}
#[derive(Copy, Clone, Serialize, Deserialize, Debug, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum Status {
    Imported,
    Queued,
    Running,
    Ready,
    Partial,
    Failed,
    Cancelled,
}
impl Status {
    pub fn busy(self) -> bool {
        matches!(self, Self::Queued | Self::Running)
    }
    pub fn usable(self) -> bool {
        matches!(self, Self::Ready | Self::Partial)
    }
}

#[derive(Clone, Serialize, Deserialize, Debug)]
pub struct Photo {
    pub id: String,
    pub batch: String,
    pub name: String,
    pub file_name: String,
    pub url: String,
    pub thumb_url: String,
    pub role: Role,
    pub sha256: String,
    pub bytes: u64,
    pub width: u32,
    pub height: u32,
    pub original: String,
    pub corrected: bool,
}
impl Photo {
    pub fn dir(&self, base: &Path) -> PathBuf {
        base.join("sources").join(&self.batch).join(&self.id)
    }
    pub fn work(&self, base: &Path) -> PathBuf {
        self.dir(base).join(if self.corrected {
            "work.jpg"
        } else {
            &self.original
        })
    }
}
#[derive(Clone, Serialize, Deserialize, Debug)]
pub struct Version {
    pub id: String,
    pub created_at: u64,
    pub finished_at: Option<u64>,
    pub engine: String,
    pub engine_sha256: String,
    pub status: Status,
    pub stage: String,
    pub preset: Preset,
    pub image_ids: Vec<String>,
    pub error: Option<String>,
    pub model_url: Option<String>,
    pub sog_url: Option<String>,
    pub cameras_url: Option<String>,
    pub log_url: String,
    pub registered: Option<usize>,
    pub warnings: Vec<String>,
    pub unregistered: Vec<String>,
    pub report_url: Option<String>,
    #[serde(default)]
    pub mask_mode: MaskMode,
    #[serde(default)]
    pub mask_status: Option<String>,
    #[serde(default)]
    pub mask_count: usize,
    #[serde(default)]
    pub mask_overrides: Vec<String>,
}

#[derive(Clone, Serialize, Deserialize, Debug)]
pub struct Project {
    pub schema_version: u32,
    pub id: String,
    pub name: String,
    pub mode: Mode,
    pub created_at: u64,
    pub status: Status,
    pub stage: String,
    pub preset: Preset,
    pub error: Option<String>,
    pub active_version: Option<String>,
    pub images: Vec<Photo>,
    pub versions: Vec<Version>,
    pub warnings: Vec<String>,
    #[serde(default)]
    pub mask_mode: MaskMode,
    #[serde(default)]
    pub mask_overrides: Vec<String>,
}
impl Project {
    pub fn new(id: String, name: String, mode: Mode) -> Self {
        Self {
            schema_version: 1,
            id,
            name,
            mode,
            created_at: now(),
            status: Status::Imported,
            stage: "已导入".into(),
            preset: Preset::default(),
            error: None,
            active_version: None,
            images: vec![],
            versions: vec![],
            warnings: vec![],
            mask_mode: MaskMode::Auto,
            mask_overrides: vec![],
        }
    }
    pub fn dir(&self, home: &Path) -> PathBuf {
        home.join(&self.id)
    }
    pub fn load(path: &Path) -> Result<Self> {
        let p: Self = serde_json::from_reader(File::open(path.join("project.json"))?)?;
        ensure!(
            p.schema_version == 1 && valid_id(&p.id) && path.ends_with(&p.id),
            "项目目录和编号不匹配"
        );
        for (i, f) in p.images.iter().enumerate() {
            ensure!(
                valid_id(&f.id)
                    && valid_id(&f.batch)
                    && matches!(f.original.as_str(), "original.jpg" | "original.png")
                    && f.file_name == format!("{:06}.jpg", i + 1),
                "原片记录异常"
            );
        }
        ensure!(p.versions.iter().all(|v| valid_id(&v.id)), "版本号不合法");
        Ok(p)
    }
    pub fn save(&self, home: &Path) -> Result<()> {
        let dir = self.dir(home);
        fs::create_dir_all(&dir)?;
        save_json(&dir.join("project.json"), self)
    }
    pub fn change(&mut self, status: Status, stage: &str, error: Option<String>) {
        self.status = status;
        self.stage = stage.into();
        self.error = error.clone();
        if status != Status::Imported {
            let v = &mut self.versions[0];
            v.status = status;
            v.stage = stage.into();
            v.error = error;
            if !status.busy() {
                v.finished_at = Some(now());
            }
            self.warnings.clone_from(&v.warnings);
        }
    }
    pub fn queue(&mut self, preset: Preset, engine: &Engine, auto: bool) -> Result<()> {
        ensure!(!self.status.busy(), "本项目在处理中，请先取消或等待完成");
        self.preset = preset;
        self.warnings.clear();
        let reason = if self.images.len() < 4 {
            Some("请补拍至至少 4 张不同角度、彼此重叠的照片".to_owned())
        } else {
            engine.reason.clone()
        };
        if let Some(reason) = reason {
            ensure!(auto, "{reason}");
            self.change(Status::Imported, "已保存原片", None);
            self.warnings.push(reason);
            return Ok(());
        }
        let id = uid();
        self.versions.insert(
            0,
            Version {
                id: id.clone(),
                created_at: now(),
                finished_at: None,
                engine: engine.name.clone(),
                engine_sha256: engine.sha256.clone(),
                status: Status::Queued,
                stage: String::new(),
                preset,
                image_ids: self.images.iter().map(|i| i.id.clone()).collect(),
                error: None,
                model_url: None,
                sog_url: None,
                cameras_url: None,
                registered: None,
                log_url: format!("/api/projects/{}/versions/{id}/log.txt", self.id),
                warnings: vec![],
                unregistered: vec![],
                report_url: None,
                mask_mode: self.mask_mode,
                mask_status: None,
                mask_count: 0,
                mask_overrides: self.mask_overrides.clone(),
            },
        );
        self.change(Status::Queued, "等待显卡空闲", None);
        Ok(())
    }
    pub fn activate(&mut self, id: &str, home: &Path) -> Result<()> {
        let v = self
            .versions
            .iter()
            .find(|v| v.id == id)
            .context("找不到这个版本")?;
        ensure!(
            v.status.usable()
                && v.model_url.is_some()
                && self
                    .dir(home)
                    .join("versions")
                    .join(id)
                    .join("out/model.ply")
                    .is_file(),
            "该版本没有可用的模型"
        );
        self.active_version = Some(id.into());
        Ok(())
    }
}
#[derive(Clone, Serialize, Debug)]
pub struct Engine {
    pub masks: bool,
    pub name: String,
    pub available: bool,
    pub reason: Option<String>,
    pub sha256: String,
    #[serde(skip)]
    pub exe: PathBuf,
    #[serde(skip)]
    pub script: PathBuf,
}
