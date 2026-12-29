class Syncr < Formula
  desc "Folder sync over untrusted pluggable storage"
  homepage "https://github.com/fg1nc/syncr"
  url "https://github.com/fg1nc/syncr/releases/download/v0.5.0/syncr-0.5.0-macos-aarch64-native.tar.gz"
  version "0.5.0"
  sha256 "854c6f891c973d4645953c759b6f902c379c22fdaf72304da28388abf4c06a3b"
  license "Apache-2.0"
  depends_on arch: :arm64
  depends_on :macos

  def install
    libexec.install Dir["*"]
    bin.install_symlink libexec/"syncr"
  end

  def caveats
    <<~EOS
      Homebrew installs only the native syncr executable. Configuration,
      credentials, repositories and synchronized files stay in the user
      directories documented in docs/DISTRIBUTION.md and are left in place
      by brew uninstall.
    EOS
  end

  test do
    assert_match "syncr #{version}", shell_output("#{bin}/syncr --version")
    assert_match "native", shell_output("#{bin}/syncr --version")
  end
end
