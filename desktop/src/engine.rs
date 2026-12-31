use crate::{App, model::*};
use anyhow::{Context, Result, bail, ensure};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File},
    io::{self, Write},
    path::{Path, PathBuf},
    process::Stdio,
};
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    process::Command,
    sync::mpsc,
};
use tokio_util::sync::CancellationToken;

const CHECKSUM: &str = "20710653b224fb12997217b23f835af5e655b41eb8cc36d6683402798e5e5063";
fn digest(path: &Path) -> Result<String> {
    let mut sha = Sha256::new();
    io::copy(&mut File::open(path)?, &mut sha)?;
    Ok(format!("{:x}", sha.finalize()))
}
impl Engine {
    pub fn detect(root: &Path, custom: Option<PathBuf>) -> Self {
        let supplied = custom.is_some();
        let exe = custom.unwrap_or_else(|| root.join(".local/spirula/v2026.12.30/spirula.exe"));
        let script = root.join("engines/spirula/run.ps1");
        let sha256 = digest(&exe).unwrap_or_default();
        let reason = if !script.is_file() || !script.with_file_name("Colmap.cs").is_file() {
            Some("引擎适配器不完整，请检查 engines/spirula".to_string())
        } else if !cfg!(windows) || sha256.is_empty() {
            Some("未找到 Windows 重建引擎，可先导入。运行安装脚本后重启工作台。".into())
        } else if !supplied && sha256 != CHECKSUM {
            Some("本地引擎校验不符，请重新安装".into())
        } else {
            None
        };
        let name = if supplied {
            format!("Spirula · 本地 {}", sha256.get(..8).unwrap_or_default())
        } else {
            "Spirula Studio v2026.12.30".into()
        };
        Self {
            name,
            available: reason.is_none(),
            reason,
            sha256,
            masks: std::env::var_os("SHIJING_U2NETP")
                .map(PathBuf::from)
                .unwrap_or_else(|| root.join(".local/spirula/masks/u2netp.onnx"))
                .is_file()
                && root.join("engines/masks").is_dir(),
            exe,
            script,
        }
    }
}

#[derive(Clone)]
pub struct Job {
    pub project: String,
    pub version: String,
    pub cancel: CancellationToken,
}

#[derive(Deserialize, Default)]
struct Report {
    mask_status: Option<String>,
    #[serde(default)]
    mask_count: usize,
    status: String,
    registered: usize,
    total: usize,
    components: usize,
    warnings: Vec<String>,
    unregistered: Vec<String>,
    error: Option<String>,
    splats: usize,
}
fn stage(token: &str) -> Option<&'static str> {
    Some(match token {
        "prepare" => "检查拍摄素材",
        "sfm" => "定位拍摄视角",
        "repair" => "重新匹配未对齐照片",
        "masks" => "正在提取物体",
        "train" => "训练三维高斯",
        "ply" => "导出三维模型",
        "sog" => "压缩浏览版本",
        "done" => "核验重建结果",
        _ => return None,
    })
}

// Keep the Windows command and all of its descendants in one kill-on-close job.
// The handle is owned only by this worker, including during cancellation and unwind.
#[cfg(windows)]
fn process_tree(child: &tokio::process::Child) -> Result<std::os::windows::io::OwnedHandle> {
    use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
    use windows_sys::Win32::System::JobObjects::*;
    let process = child.raw_handle().context("启动的引擎已经退出")?;
    // SAFETY: New non-inheritable job, valid stack struct and borrowed process handle.
    // OwnedHandle takes exclusive ownership of the successful CreateJobObjectW result.
    unsafe {
        let raw = CreateJobObjectW(std::ptr::null(), std::ptr::null());
        if raw.is_null() {
            return Err(io::Error::last_os_error().into());
        }
        let handle = OwnedHandle::from_raw_handle(raw);
        let mut info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        if SetInformationJobObject(
            handle.as_raw_handle(),
            JobObjectExtendedLimitInformation,
            std::ptr::from_ref(&info).cast(),
            size_of_val(&info) as u32,
        ) == 0
            || AssignProcessToJobObject(handle.as_raw_handle(), process) == 0
        {
            return Err(io::Error::last_os_error().into());
        }
        Ok(handle)
    }
}
fn inputs(app: &App, job: &Job, p: &Project, dir: &Path) -> Result<()> {
    let base = p.dir(&app.home);
    let work = dir.join("images");
    fs::create_dir_all(&work)?;
    let v = &p.versions[0];
    save_json(
        &dir.join("input.json"),
        &serde_json::json!({
            "schema_version":1,"app":env!("CARGO_PKG_VERSION"),"revision":option_env!("SHIJING_REVISION"),
            "engine_sha256":v.engine_sha256,"engine":v.engine,"adapter_sha256":digest(&app.engine.script)?,
            "project_id":p.id,"version_id":v.id,"mode":p.mode,"preset":p.preset,"images":p.images,
            "mask_mode":v.mask_mode,"mask_overrides":v.mask_overrides
        }),
    )?;
    ensure!(
        fs2::available_space(dir)? >= 512 * 1024 * 1024,
        "剩余空间不足 512 MiB，已保留原片"
    );
    ensure!(
        digest(&app.engine.exe)? == v.engine_sha256,
        "引擎已变更，请重启工作台后生成新版"
    );
    for img in &p.images {
        ensure!(!job.cancel.is_cancelled(), "已取消");
        let original = img.dir(&base).join(&img.original);
        if p.mode == Mode::Object
            && v.mask_mode == MaskMode::Auto
            && v.mask_overrides.contains(&img.id)
        {
            let folder = dir.join("overrides");
            fs::create_dir_all(&folder)?;
            fs::copy(
                base.join("overrides").join(format!("{}.png", img.id)),
                folder.join(format!("{}.png", img.file_name)),
            )?;
        }
        ensure!(
            digest(&original).is_ok_and(|s| s == img.sha256),
            "原片 {} 缺失或校验失败，请检查原片库",
            img.name
        );
        let src = img.work(&base);
        let dst = work.join(&img.file_name);
        // The fixed adapter opens these read-only. Do not expose a hard link to an external engine.
        if v.engine_sha256 != CHECKSUM || fs::hard_link(&src, &dst).is_err() {
            fs::copy(&src, &dst)?;
        }
    }
    Ok(())
}
async fn run(app: &App, job: &Job, p: Project, dir: &Path) -> Result<()> {
    let prep = (app.clone(), job.clone(), p.clone(), dir.to_owned());
    tokio::task::spawn_blocking(move || inputs(&prep.0, &prep.1, &prep.2, &prep.3)).await??;
    ensure!(!job.cancel.is_cancelled(), "已取消");
    let mut log = File::create(dir.join("log.txt"))?;
    writeln!(
        log,
        "{} · {:?} · {} 张",
        app.engine.name,
        p.preset,
        p.images.len()
    )?;
    let mut command = Command::new("powershell.exe");
    #[cfg(windows)]
    command.creation_flags(0x08000000);
    command
        .current_dir(dir)
        .args([
            "-NoLogo",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-File",
        ])
        .arg(&app.engine.script)
        .arg("-Images")
        .arg(dir.join("images"))
        .arg("-Output")
        .arg(dir.join("out"))
        .arg("-Mode")
        .arg(match p.mode {
            Mode::Object => "object",
            Mode::Space => "space",
        })
        .arg("-Preset")
        .arg(match p.preset {
            Preset::Quick => "quick",
            Preset::Standard => "standard",
            Preset::Quality => "quality",
        })
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(File::create(dir.join("errors.log"))?)
        .kill_on_drop(true);
    command
        .arg("-MaskMode")
        .arg(if p.mask_mode == MaskMode::Auto {
            "auto"
        } else {
            "off"
        });
    if dir.join("overrides").is_dir() {
        command.arg("-MaskOverrides").arg(dir.join("overrides"));
    }
    // Windows PowerShell must load its own modules even when invoked by PowerShell 7.
    command
        .env_remove("PSModulePath")
        .env("SHIJING_SPIRULA", &app.engine.exe);
    let mut child = command.spawn().context("无法启动 PowerShell 引擎进程")?;
    #[cfg(windows)]
    let tree = process_tree(&child).context("无法隔离引擎进程")?;
    let mut stdout = BufReader::new(child.stdout.take().context("无进度通道")?).lines();
    let mut open = true;
    let deadline = tokio::time::sleep(std::time::Duration::from_secs(6 * 3600));
    tokio::pin!(deadline);
    loop {
        tokio::select! {
            biased;
            _=job.cancel.cancelled()=>{
                #[cfg(windows)] drop(tree);
                let _=child.kill().await;
                bail!("已取消");
            }
            _=&mut deadline=>bail!("单次重建超过运行时限"),
            line=stdout.next_line(),if open=>{
                let Some(line)=line? else{open=false;continue};
                writeln!(log,"{line}")?;
                if let Some(label)=line.trim().strip_prefix("SHIJING_STAGE ").and_then(stage) {
                    app.modify(&job.project,|p|{
                        ensure!(p.versions[0].id==job.version && p.status.busy(),"任务已结束");
                        p.change(Status::Running,label,None);Ok(())
                    })?;
                }
            }
            result=child.wait()=>{
                let code=result?;
                ensure!(code.success(),"引擎退出 {code}，请查看重建日志");
                break;
            }
        }
    }
    Ok(())
}
fn finish(p: &mut Project, job: &Job, dir: &Path, result: Result<()>) {
    if p.versions[0].id != job.version || !p.status.busy() {
        return;
    }
    let out = dir.join("out");
    let prefix = format!("/api/projects/{}/versions/{}/", p.id, job.version);
    let v = &mut p.versions[0];
    let report = fs::read(out.join("report.json"))
        .ok()
        .and_then(|b| serde_json::from_slice::<Report>(&b).ok());
    if let Some(r) = &report {
        v.report_url = Some(format!("{prefix}report.json"));
        v.mask_count = r.mask_count;
        v.mask_status.clone_from(&r.mask_status);
        v.registered = Some(r.registered);
        v.warnings.clone_from(&r.warnings);
        v.unregistered.clone_from(&r.unregistered);
    }
    if job.cancel.is_cancelled() {
        p.change(Status::Cancelled, "已取消，原片已保留", None);
        return;
    }
    let r = report.unwrap_or_default();
    if let Some(reason) = r.error.or_else(|| result.err().map(|e| format!("{e:#}"))) {
        p.change(Status::Failed, "重建中断", Some(reason));
        return;
    }
    if r.status != "completed"
        || r.registered < 4
        || r.total != v.image_ids.len()
        || r.registered > r.total
        || r.splats == 0
        || !fs::metadata(out.join("model.ply")).is_ok_and(|f| f.len() >= 128)
    {
        p.change(
            Status::Failed,
            "结果不完整",
            Some("未获得有效模型或重建报告".into()),
        );
        return;
    }
    v.model_url = Some(format!("{prefix}model.ply"));
    if out.join("model.sog").is_file() {
        v.sog_url = Some(format!("{prefix}model.sog"));
    }
    if out.join("cameras.json").is_file() {
        v.cameras_url = Some(format!("{prefix}cameras.json"));
    }
    if p.active_version.is_none() {
        p.active_version = Some(job.version.clone())
    }
    if r.registered < r.total || r.components > 1 {
        p.change(Status::Partial, "已保留可用部分", None)
    } else {
        p.change(Status::Ready, "重建完成", None)
    }
}
pub async fn worker(app: App, mut rx: mpsc::UnboundedReceiver<Job>) {
    while let Some(job) = rx.recv().await {
        let p = app.modify(&job.project, |p| {
            ensure!(
                p.status == Status::Queued
                    && p.versions[0].id == job.version
                    && !job.cancel.is_cancelled(),
                "排队已取消"
            );
            p.change(Status::Running, "整理原片", None);
            Ok(())
        });
        let Ok(p) = p else { continue };
        let dir = p.dir(&app.home).join("versions").join(&job.version);
        let result = run(&app, &job, p, &dir).await;
        if let Err(e) = app.modify(&job.project, |p| {
            finish(p, &job, &dir, result);
            Ok(())
        }) {
            tracing::error!("写入重建结果失败 {e:#}");
        }
        app.index.lock().unwrap().jobs.remove(&job.version);
    }
}
