use crate::*;
use axum::{body::Bytes, extract::Query};
use image::{ImageDecoder, ImageFormat, ImageReader};
use tempfile::NamedTempFile;

fn select<'a>(p: &'a Project, version: &str, file: &str) -> Result<&'a Photo> {
    ensure!(p.mode == Mode::Object, "空间作品保留环境");
    let id = file.strip_suffix(".png").context("无效的掩码名称")?;
    let v = p
        .versions
        .iter()
        .find(|v| v.id == version)
        .context("版本不存在")?;
    ensure!(v.image_ids.iter().any(|s| s == id), "照片不属于该版本");
    p.images.iter().find(|i| i.id == id).context("原片不存在")
}
pub async fn load(
    State(app): State<App>,
    Params((id, version, file)): Three,
    r: Request,
) -> Api<Response> {
    let p = app.project(&id)?;
    let f = select(&p, &version, &file)?;
    let base = p.dir(&app.home);
    let path = if p.mask_overrides.contains(&f.id) {
        base.join("overrides").join(format!("{}.png", f.id))
    } else {
        base.join("versions")
            .join(version)
            .join("out/masks")
            .join(format!("{}.png", f.file_name))
    };
    stream(path, r).await
}
#[derive(Deserialize)]
pub struct Change {
    #[serde(default)]
    reset: bool,
}
fn prepare(dir: &Path, data: Bytes, width: u32, height: u32) -> Result<NamedTempFile> {
    let decoder =
        ImageReader::with_format(std::io::Cursor::new(data), ImageFormat::Png).into_decoder()?;
    ensure!(
        decoder.dimensions() == (width, height) && decoder.total_bytes() <= 512 * 1024 * 1024,
        "掩码尺寸应与工作图一致"
    );
    let img = image::DynamicImage::from_decoder(decoder)?;
    ensure!(
        !img.color().has_alpha()
            || img
                .as_rgba8()
                .is_some_and(|r| r.pixels().all(|p| p.0[3] == 255)),
        "请提交不含透明区域的灰度掩码"
    );
    let gray = img.into_luma8();
    ensure!(gray.as_raw().iter().any(|&v| v > 0), "请至少保留一部分物体");
    fs::create_dir_all(dir)?;
    let mut tmp = NamedTempFile::new_in(dir)?;
    gray.write_to(&mut tmp, ImageFormat::Png)?;
    tmp.as_file().sync_all()?;
    Ok(tmp)
}
pub async fn save(
    State(app): State<App>,
    Params((id, version, file)): Three,
    Query(change): Query<Change>,
    data: Bytes,
) -> Api<Json<Project>> {
    let _permit = app.imports.acquire().await?;
    let p = app.project(&id)?;
    let f = select(&p, &version, &file)?;
    let dir = p.dir(&app.home).join("overrides");
    let path = dir.join(format!("{}.png", f.id));
    let (width, height) = (f.width, f.height);
    let temp = if change.reset {
        None
    } else {
        Some(tokio::task::spawn_blocking(move || prepare(&dir, data, width, height)).await??)
    };
    let updated = app.modify(&id, |p| {
        ensure!(!p.status.busy(), "重建完成后才能修改掩码");
        p.mask_overrides.retain(|s| s != &f.id);
        if let Some(t) = temp {
            t.persist(&path)?;
            p.mask_overrides.push(f.id.clone());
        }
        Ok(())
    })?;
    if change.reset && path.is_file() {
        fs::remove_file(path)?;
    }
    Ok(Json(updated))
}
