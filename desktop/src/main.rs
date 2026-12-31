#[tokio::main]
async fn main() -> anyhow::Result<()> {
    shijing::serve().await
}
