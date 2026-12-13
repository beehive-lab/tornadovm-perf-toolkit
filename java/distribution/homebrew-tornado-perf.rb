# SPDX-License-Identifier: Apache-2.0
# Homebrew formula for tornado-perf, made by java/dist.sh for each release (version, URL and checksum filled in).
# Put it in a tap (e.g. a repository named homebrew-tornadovm, as Formula/tornado-perf.rb); users then run:
#   brew install beehive-lab/tornadovm/tornado-perf
class TornadoPerf < Formula
  desc "TornadoVM Performance Toolkit: profile TornadoVM applications"
  homepage "https://github.com/beehive-lab/tornadovm-perf-toolkit"
  url "https://github.com/beehive-lab/tornadovm-perf-toolkit/releases/download/v@VERSION@/tornado-perf-@VERSION@.tar.gz"
  sha256 "@SHA256@"
  license "Apache-2.0"

  depends_on "openjdk@21"

  def install
    libexec.install Dir["*"]
    env = Language::Java.overridable_java_home_env("21")
    (bin/"tornado-perf").write_env_script libexec/"bin/tornado-perf", env
    (bin/"tornadovm-perf-toolkit").write_env_script libexec/"bin/tornadovm-perf-toolkit", env  # the window
  end

  test do
    assert_match "\"contract\": 1", shell_output("#{bin}/tornado-perf --json goals")
  end
end
