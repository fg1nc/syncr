cask "syncr-app" do
  version "0.5.0"
  sha256 "0000000000000000000000000000000000000000000000000000000000000000"

  url "https://github.com/fg1nc/syncr/releases/download/v0.5.0/syncr-0.5.0-macos-aarch64-app.zip"
  name "Syncr"
  desc "Menu bar app for syncr, with the native command inside it"
  homepage "https://github.com/fg1nc/syncr"

  depends_on arch: :arm64
  depends_on macos: :ventura

  app "Syncr.app"

  uninstall quit: "io.fginc.syncr.menubar"

  caveats <<~EOS
    Opening the app starts syncing. Quit menu bar icon leaves syncing
    active.

    brew upgrade restarts syncing as the new version. What you stopped or
    paused stays that way. Choose Stop Syncr before brew uninstall.

    Check the release notes for Apple notarisation before opening a
    downloaded app. The archive checksum alone cannot confirm it.

    The app leaves existing commands alone. Before uninstalling, disable
    Start at login and remove the app's own ~/.local/bin/syncr link from
    the menu. Leave a link to another installation in place.

    Configuration, credentials, repositories and synchronized files stay in
    the user directories documented in docs/DISTRIBUTION.md, and are left in
    place by brew uninstall.
  EOS
end
