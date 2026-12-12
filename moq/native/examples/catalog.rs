//! Local WebTransport fixture. Expects a short-lived localhost P-256 certificate.
use std::sync::Arc;

use ai_control_moq::{Identity, Publication, endpoint_matches, listen};
use anyhow::{Context, Result};
use moq_net::SessionError;

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<()> {
    let mut args = std::env::args().skip(1);
    let cert = std::fs::read(args.next().context("certificate DER path")?)?;
    let key = std::fs::read(args.next().context("PKCS#8 DER path")?)?;
    let host = "localhost";
    let mut listener = listen(
        "[::1]:0".parse()?,
        Arc::new(Identity::new(host.into(), vec![cert], key)?),
    )
    .await?;
    let port = listener.local_addr().context("listener address")?.port();
    println!("{port}");
    loop {
        let request = listener.accept().await?;
        if !endpoint_matches(&request, host, port) {
            request.reject(SessionError::Unauthorized);
            continue;
        }
        tokio::spawn(async move {
            let publication = Publication::new("ai-control/fixture/screen", None, false)?;
            let session = request.with_publisher(&publication.origin).ok().await?;
            let _ = session.closed().await;
            Ok::<_, anyhow::Error>(())
        });
    }
}
