#!/usr/bin/env python3
"""R9~R11 发布签名流水线与版本登记本地单测（无需真实 secrets / apksigner）。

覆盖：
- release/version_props.py：versionCode >=10000 单调 +1、versionName 派生/校验、原子回写；
- release/check_apk_signature.sh：证书 SHA-256 比对正反用例（用 openssl/keytool 生成自签证书）、
  v2/v3 校验、多签名者拒绝、POLYDACT_CERT_SHA256 防篡改；
- release/publish_android.sh：无 secrets 本地 dry-run 不写文件；用 mock apksigner/zipalign
  跑通真实签名路径（keystore 权限 600、trap 清理、不打印密码/keystore、资产与 build-info 内容）；
- release/*.sh 的 bash -n / shellcheck（若本机有 shellcheck）。
"""

from __future__ import annotations

import base64
import hashlib
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RELEASE_DIR = ROOT / "release"
VERSION_TOOL = RELEASE_DIR / "version_props.py"
PUBLISH = RELEASE_DIR / "publish_android.sh"
CHECK = RELEASE_DIR / "check_apk_signature.sh"
GEN = RELEASE_DIR / "gen_expected_cert_sha256.sh"

REV = "b31e66e88d4469faff21e27111387f2879f31d89"
REV2 = "abcdef0123456789abcdef0123456789abcdef01"
ZERO_FP = "0" * 64


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def run_cmd(
    cmd: list[str],
    *,
    env: dict[str, str] | None = None,
    cwd: Path | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        cwd=str(cwd or ROOT),
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )


def clean_env(**extra: str) -> dict[str, str]:
    env = os.environ.copy()
    for key in list(env):
        if key.startswith("POLYDACT_") or key in {
            "RUNNER_TEMP",
            "GITHUB_STEP_SUMMARY",
            "APKSIGNER",
            "ZIPALIGN",
        }:
            env.pop(key, None)
    env.update(extra)
    return env


def parse_kv(text: str) -> dict[str, str]:
    out: dict[str, str] = {}
    for line in text.splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            out[key.strip()] = value.strip()
    return out


def write_exec(path: Path, content: str) -> None:
    path.write_text(textwrap.dedent(content).lstrip(), encoding="utf-8")
    path.chmod(0o755)


def make_fake_apksigner(path: Path, fp: str) -> None:
    """mock apksigner：verify 打印 v2/v3 与证书指纹；sign 校验参数/权限后复制输入。"""
    content = f"""\
        #!/usr/bin/env bash
        set -euo pipefail
        if [ "${{1:-}}" = "verify" ]; then
          case " $* " in
            *" --min-sdk-version 24 "*) ;;
            *) echo "fake apksigner: verify missing --min-sdk-version 24" >&2; exit 13 ;;
          esac
          if [ "${{FAKE_VERIFY_RC:-0}}" != "0" ]; then
            echo "DOES NOT VERIFY" >&2
            exit "${{FAKE_VERIFY_RC}}"
          fi
          echo "Verifies"
          echo "Verified using v1 scheme (JAR signing): false"
          echo "Verified using v2 scheme (APK Signature Scheme v2): ${{FAKE_V2:-true}}"
          echo "Verified using v3 scheme (APK Signature Scheme v3): ${{FAKE_V3:-true}}"
          echo "Verified using v4 scheme (APK Signature Scheme v4): false"
          if [ "${{FAKE_APKSIGNER_FORMAT:-legacy}}" = "v37" ]; then
            # build-tools 37+ 的 --print-certs 格式
            echo "Number of signers: 1"
            echo "V3.0 Signer: certificate DN: CN=Polydact Test, OU=Android, O=Polydact, C=CN"
            echo "V3.0 Signer: certificate SHA-256 digest: {fp}"
            echo "V3.0 Signer: certificate SHA-1 digest: 00:00:00"
            echo "V3.0 Signer: certificate MD5 digest: 00:00:00"
            if [ "${{FAKE_SECOND_SIGNER:-0}}" = "1" ]; then
              echo "V2 Signer #2: certificate SHA-256 digest: {ZERO_FP}"
            fi
          else
            echo "Signer #1 certificate DN: CN=Polydact Test, OU=Android, O=Polydact, C=CN"
            echo "Signer #1 certificate SHA-256 digest: {fp}"
            echo "Signer #1 certificate SHA-1 digest: 00:00:00"
            echo "Signer #1 certificate MD5 digest: 00:00:00"
            if [ "${{FAKE_SECOND_SIGNER:-0}}" = "1" ]; then
              echo "Signer #2 certificate SHA-256 digest: {ZERO_FP}"
            fi
          fi
          exit 0
        fi
        if [ "${{1:-}}" = "sign" ]; then
          out=""
          ks=""
          prev=""
          for arg in "$@"; do
            if [ "$prev" = "--out" ]; then out="$arg"; fi
            if [ "$prev" = "--ks" ]; then ks="$arg"; fi
            prev="$arg"
          done
          input="${{!#}}"
          [ -n "$out" ] || {{ echo "fake apksigner: missing --out" >&2; exit 2; }}
          [ -n "$ks" ] && [ -s "$ks" ] || {{ echo "fake apksigner: missing keystore" >&2; exit 3; }}
          mode="$(stat -c '%a' "$ks")"
          [ "$mode" = "600" ] || {{ echo "fake apksigner: keystore mode $mode != 600" >&2; exit 4; }}
          case " $* " in
            *" env:POLYDACT_KEYSTORE_PASSWORD "*) ;;
            *) echo "fake apksigner: missing env: ks pass" >&2; exit 5 ;;
          esac
          case " $* " in
            *" env:POLYDACT_KEY_PASSWORD "*) ;;
            *) echo "fake apksigner: missing env: key pass" >&2; exit 6 ;;
          esac
          case " $* " in
            *" --v2-signing-enabled true "*) ;;
            *) echo "fake apksigner: v2 not enabled" >&2; exit 7 ;;
          esac
          case " $* " in
            *" --v3-signing-enabled true "*) ;;
            *) echo "fake apksigner: v3 not enabled" >&2; exit 8 ;;
          esac
          case " $* " in
            *" --v1-signing-enabled false "*) ;;
            *) echo "fake apksigner: v1 not disabled" >&2; exit 9 ;;
          esac
          if [ -n "${{POLYDACT_KEYSTORE_PASSWORD:-}}" ]; then
            case " $* " in
              *"$POLYDACT_KEYSTORE_PASSWORD"*)
                echo "fake apksigner: keystore password leaked in argv" >&2
                exit 10
                ;;
            esac
          fi
          if [ -n "${{POLYDACT_KEY_PASSWORD:-}}" ]; then
            case " $* " in
              *"$POLYDACT_KEY_PASSWORD"*)
                echo "fake apksigner: key password leaked in argv" >&2
                exit 11
                ;;
            esac
          fi
          cp "$input" "$out"
          exit 0
        fi
        echo "fake apksigner: unsupported invocation: $*" >&2
        exit 12
    """
    write_exec(path, content)


def make_fake_zipalign(path: Path) -> None:
    write_exec(
        path,
        """\
        #!/usr/bin/env bash
        set -euo pipefail
        args=("$@")
        n=${#args[@]}
        input="${args[$((n-2))]}"
        output="${args[$((n-1))]}"
        cp "$input" "$output"
        """,
    )


def make_zip_apk(path: Path) -> None:
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("AndroidManifest.xml", b"fake-manifest")
        zf.writestr("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n")
        zf.writestr("META-INF/CERT.RSA", b"old-debug-signature")


class VersionPropsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="version-props-test-")
        self.root = Path(self.tmp.name)
        self.vf = self.root / "version.properties"
        self.vf.write_text(
            "versionCode=10000\nversionName=1.0.0-b31e66e8\n", encoding="utf-8"
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_plan_derives_version_name_and_does_not_modify_file(self) -> None:
        before = self.vf.read_text(encoding="utf-8")
        proc = run_cmd(
            [sys.executable, str(VERSION_TOOL), "plan", "--version-file", str(self.vf), "--chromium-rev", REV2]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        kv = parse_kv(proc.stdout)
        self.assertEqual(kv["versionCode"], "10000")
        self.assertEqual(kv["versionName"], "1.0.0-abcdef01")
        self.assertEqual(kv["nextVersionCode"], "10001")
        self.assertEqual(self.vf.read_text(encoding="utf-8"), before)

    def test_bump_increments_and_writes_back_atomically(self) -> None:
        proc = run_cmd(
            [sys.executable, str(VERSION_TOOL), "bump", "--version-file", str(self.vf), "--chromium-rev", REV2]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        kv = parse_kv(proc.stdout)
        self.assertEqual(kv["publishedVersionCode"], "10000")
        self.assertEqual(kv["nextVersionCode"], "10001")
        text = self.vf.read_text(encoding="utf-8")
        self.assertIn("versionCode=10001", text)
        self.assertIn("versionName=1.0.0-abcdef01", text)
        self.assertEqual(list(self.root.glob(".version.properties.*")), [])

        proc2 = run_cmd(
            [sys.executable, str(VERSION_TOOL), "bump", "--version-file", str(self.vf), "--chromium-rev", REV2]
        )
        self.assertEqual(proc2.returncode, 0, proc2.stderr)
        self.assertIn("versionCode=10002", self.vf.read_text(encoding="utf-8"))

    def test_invalid_inputs_rejected(self) -> None:
        for bad_rev in ("abc", "g" * 40, "a" * 39):
            proc = run_cmd(
                [sys.executable, str(VERSION_TOOL), "plan", "--version-file", str(self.vf), "--chromium-rev", bad_rev]
            )
            self.assertNotEqual(proc.returncode, 0, bad_rev)
            self.assertIn("chromium_rev", proc.stderr)

        bad_files = [
            "versionCode=9999\nversionName=1.0.0-b31e66e8\n",
            "versionCode=abc\nversionName=1.0.0-b31e66e8\n",
            "versionCode=10000\nversionName=1.0.0-BAD\n",
            "versionCode=10000\nversionCode=10001\nversionName=1.0.0-b31e66e8\n",
            "versionCode=10000\n",
            "versionCode=10000\nversionName=1.0.0-b31e66e8\nunknown=1\n",
        ]
        for content in bad_files:
            self.vf.write_text(content, encoding="utf-8")
            proc = run_cmd(
                [sys.executable, str(VERSION_TOOL), "plan", "--version-file", str(self.vf), "--chromium-rev", REV]
            )
            self.assertNotEqual(proc.returncode, 0, content)

        proc = run_cmd(
            [sys.executable, str(VERSION_TOOL), "plan", "--version-file", str(self.root / "missing"), "--chromium-rev", REV]
        )
        self.assertNotEqual(proc.returncode, 0)

    def test_repo_version_file_is_valid_and_can_plan(self) -> None:
        chrom_version = ROOT / "kernel" / "CHROMIUM_VERSION"
        rev = next(
            line.strip()
            for line in chrom_version.read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.strip().startswith("#")
        )
        proc = run_cmd(
            [sys.executable, str(VERSION_TOOL), "plan", "--chromium-rev", rev]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        kv = parse_kv(proc.stdout)
        self.assertGreaterEqual(int(kv["versionCode"]), 10000)
        self.assertEqual(kv["versionName"], f"1.0.0-{rev[:8].lower()}")
        self.assertEqual(int(kv["nextVersionCode"]), int(kv["versionCode"]) + 1)


class CertGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = tempfile.TemporaryDirectory(prefix="cert-guard-test-")
        cls.root = Path(cls.tmp.name)
        cls.openssl = shutil.which("openssl")
        cls.keytool = shutil.which("keytool")
        if not cls.openssl:
            raise unittest.SkipTest("openssl not available")
        cls.cert = cls.root / "cert.pem"
        cls.key = cls.root / "key.pem"
        proc = run_cmd(
            [
                cls.openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", str(cls.key), "-out", str(cls.cert), "-days", "2",
                "-subj", "/CN=Polydact Test/OU=Android/O=Polydact/C=CN", "-sha256",
            ]
        )
        if proc.returncode != 0:
            raise AssertionError(f"openssl req failed: {proc.stderr}")
        out = run_cmd(
            [cls.openssl, "x509", "-in", str(cls.cert), "-noout", "-fingerprint", "-sha256"]
        )
        cls.fp = out.stdout.strip().split("=", 1)[1].replace(":", "").lower()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.tmp.cleanup()

    def setUp(self) -> None:
        self.case_tmp = tempfile.TemporaryDirectory(prefix="cert-guard-case-")
        self.dir = Path(self.case_tmp.name)
        self.apk = self.dir / "dummy.apk"
        self.apk.write_bytes(b"dummy-apk")
        self.apksigner = self.dir / "apksigner"
        make_fake_apksigner(self.apksigner, self.fp)

    def tearDown(self) -> None:
        self.case_tmp.cleanup()

    def write_expected(self, content: str) -> Path:
        p = self.dir / "expected.txt"
        p.write_text(content, encoding="utf-8")
        return p

    def run_guard(self, expected: Path, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
        return run_cmd(
            ["bash", str(CHECK), str(self.apk), str(expected), str(self.apksigner)],
            env=env if env is not None else clean_env(),
        )

    def test_gen_script_from_openssl_cert(self) -> None:
        proc = run_cmd(["bash", str(GEN), str(self.cert)])
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.strip(), self.fp)

    def test_guard_positive_with_comments_and_colon_uppercase(self) -> None:
        colon_upper = ":".join(self.fp[i : i + 2] for i in range(0, 64, 2)).upper()
        expected = self.write_expected(f"# comment\n# alias=polydact-release\n{colon_upper}\n")
        proc = self.run_guard(expected)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        kv = parse_kv(proc.stdout)
        self.assertEqual(kv["v2_verified"], "true")
        self.assertEqual(kv["v3_verified"], "true")
        self.assertEqual(kv["cert_sha256"], self.fp)
        self.assertEqual(kv["cert_expected"], self.fp)

    def test_guard_positive_with_sha256_key(self) -> None:
        expected = self.write_expected(f"sha256={self.fp}\n")
        proc = self.run_guard(expected)
        self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_guard_negative_mismatch(self) -> None:
        expected = self.write_expected(f"{ZERO_FP}\n")
        proc = self.run_guard(expected)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("mismatch", proc.stderr)
        self.assertIn(self.fp, proc.stderr)

    def test_guard_negative_placeholder_and_multiple(self) -> None:
        expected = self.write_expected("REPLACE_WITH_64_HEX_SHA256_FROM_KEYTOOL\n")
        proc = self.run_guard(expected)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("placeholder", proc.stderr)

        expected = self.write_expected(f"{self.fp}\n{ZERO_FP}\n")
        proc = self.run_guard(expected)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("exactly one", proc.stderr)

        proc = self.run_guard(self.dir / "missing.txt")
        self.assertNotEqual(proc.returncode, 0)

    def test_guard_negative_verify_failure_and_schemes(self) -> None:
        expected = self.write_expected(f"{self.fp}\n")
        for env_extra, needle in (
            ({"FAKE_VERIFY_RC": "1"}, "apksigner verify failed"),
            ({"FAKE_V2": "false"}, "v2 signature scheme"),
            ({"FAKE_V3": "false"}, "v3 signature scheme"),
            ({"FAKE_SECOND_SIGNER": "1"}, "multiple signers"),
        ):
            proc = self.run_guard(expected, env=clean_env(**env_extra))
            self.assertNotEqual(proc.returncode, 0, env_extra)
            self.assertIn(needle, proc.stderr, env_extra)

    def test_guard_positive_v37_signer_format(self) -> None:
        # build-tools 37+ 用 "V3.0 Signer: certificate SHA-256 digest: " 而非 "Signer #1 ..."
        expected = self.write_expected(f"{self.fp}\n")
        proc = self.run_guard(expected, env=clean_env(FAKE_APKSIGNER_FORMAT="v37"))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        kv = parse_kv(proc.stdout)
        self.assertEqual(kv["cert_sha256"], self.fp)
        self.assertEqual(kv["cert_expected"], self.fp)

    def test_guard_negative_v37_mismatch(self) -> None:
        expected = self.write_expected(f"{ZERO_FP}\n")
        proc = self.run_guard(expected, env=clean_env(FAKE_APKSIGNER_FORMAT="v37"))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("mismatch", proc.stderr)

    def test_guard_negative_v37_second_signer(self) -> None:
        expected = self.write_expected(f"{self.fp}\n")
        proc = self.run_guard(
            expected, env=clean_env(FAKE_APKSIGNER_FORMAT="v37", FAKE_SECOND_SIGNER="1")
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("multiple signers", proc.stderr)

    def test_guard_cert_secret_extra_check(self) -> None:
        expected = self.write_expected(f"{self.fp}\n")
        proc = self.run_guard(expected, env=clean_env(POLYDACT_CERT_SHA256=self.fp.upper()))
        self.assertEqual(proc.returncode, 0, proc.stderr)

        proc = self.run_guard(expected, env=clean_env(POLYDACT_CERT_SHA256=ZERO_FP))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("POLYDACT_CERT_SHA256", proc.stderr)

        proc = self.run_guard(expected, env=clean_env(POLYDACT_CERT_SHA256="not-a-fingerprint"))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("POLYDACT_CERT_SHA256", proc.stderr)

    def test_gen_script_from_apk_mock(self) -> None:
        proc = run_cmd(["bash", str(GEN), str(self.apk), str(self.apksigner)])
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.strip(), self.fp)

    def test_gen_script_from_apk_mock_v37_format(self) -> None:
        proc = run_cmd(
            ["bash", str(GEN), str(self.apk), str(self.apksigner)],
            env=clean_env(FAKE_APKSIGNER_FORMAT="v37"),
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.strip(), self.fp)

    @unittest.skipUnless(shutil.which("keytool"), "keytool not available")
    def test_keytool_openssl_fingerprint_consistency(self) -> None:
        ks = self.dir / "polydact-test.p12"
        alias = "polydact-release"
        password = "test-store-pass-123"
        proc = run_cmd(
            [
                "keytool", "-genkeypair", "-storetype", "PKCS12",
                "-keystore", str(ks), "-alias", alias,
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
                "-dname", "CN=Polydact Test, OU=Android, O=Polydact, C=CN",
                "-storepass", password, "-keypass", password,
            ]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        exported = self.dir / "exported.pem"
        proc = run_cmd(
            [
                "keytool", "-exportcert", "-rfc", "-keystore", str(ks),
                "-alias", alias, "-storepass", password, "-file", str(exported),
            ]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        openssl_fp = run_cmd(
            [self.openssl, "x509", "-in", str(exported), "-noout", "-fingerprint", "-sha256"]
        )
        self.assertEqual(openssl_fp.returncode, 0, openssl_fp.stderr)
        fp_from_openssl = openssl_fp.stdout.strip().split("=", 1)[1].replace(":", "").lower()

        listing = run_cmd(
            ["keytool", "-list", "-v", "-keystore", str(ks), "-alias", alias, "-storepass", password]
        )
        self.assertEqual(listing.returncode, 0, listing.stderr)
        fp_lines = [line for line in listing.stdout.splitlines() if "SHA256:" in line]
        self.assertTrue(fp_lines, listing.stdout)
        fp_from_keytool = fp_lines[0].split("SHA256:", 1)[1].strip().replace(":", "").lower()
        self.assertEqual(fp_from_keytool, fp_from_openssl)

        gen = run_cmd(["bash", str(GEN), str(exported)])
        self.assertEqual(gen.returncode, 0, gen.stderr)
        self.assertEqual(gen.stdout.strip(), fp_from_openssl)

        expected = self.write_expected(f"# generated by keytool/openssl\n{fp_from_openssl}\n")
        keytool_apksigner = self.dir / "apksigner-keytool"
        make_fake_apksigner(keytool_apksigner, fp_from_openssl)
        guard = run_cmd(
            ["bash", str(CHECK), str(self.apk), str(expected), str(keytool_apksigner)],
            env=clean_env(),
        )
        self.assertEqual(guard.returncode, 0, guard.stderr)

        other = self.dir / "other.p12"
        proc = run_cmd(
            [
                "keytool", "-genkeypair", "-storetype", "PKCS12",
                "-keystore", str(other), "-alias", alias,
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
                "-dname", "CN=Other Test, OU=Android, O=Polydact, C=CN",
                "-storepass", "other-pass-456", "-keypass", "other-pass-456",
            ]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        other_pem = self.dir / "other.pem"
        proc = run_cmd(
            [
                "keytool", "-exportcert", "-rfc", "-keystore", str(other),
                "-alias", alias, "-storepass", "other-pass-456", "-file", str(other_pem),
            ]
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        other_fp = run_cmd(["bash", str(GEN), str(other_pem)]).stdout.strip()
        self.assertNotEqual(other_fp, fp_from_openssl)

        # 用另一张证书的指纹作为 expected -> 必须失败
        wrong_expected = self.dir / "wrong-expected.txt"
        wrong_expected.write_text(other_fp + "\n", encoding="utf-8")
        guard_bad = run_cmd(
            ["bash", str(CHECK), str(self.apk), str(wrong_expected), str(keytool_apksigner)],
            env=clean_env(),
        )
        self.assertNotEqual(guard_bad.returncode, 0)
        self.assertIn("mismatch", guard_bad.stderr)


class PublishDryRunTest(unittest.TestCase):
    def test_scripts_syntax_and_shellcheck(self) -> None:
        scripts = sorted(RELEASE_DIR.glob("*.sh"))
        self.assertGreaterEqual(len(scripts), 4)
        for script in scripts:
            proc = run_cmd(["bash", "-n", str(script)])
            self.assertEqual(proc.returncode, 0, f"{script}: {proc.stderr}")
        shellcheck = shutil.which("shellcheck")
        if shellcheck:
            for script in scripts:
                proc = run_cmd([shellcheck, "-x", str(script)])
                self.assertEqual(proc.returncode, 0, f"{script}: {proc.stdout}{proc.stderr}")

    def test_help_without_secrets(self) -> None:
        proc = run_cmd(["bash", str(PUBLISH), "--help"], env=clean_env())
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("--dry-run", proc.stdout)

    def test_dry_run_without_secrets_and_does_not_write(self) -> None:
        with tempfile.TemporaryDirectory(prefix="publish-dry-run-") as tmp:
            root = Path(tmp)
            vf = root / "version.properties"
            vf.write_text("versionCode=10000\nversionName=1.0.0-b31e66e8\n", encoding="utf-8")
            before = vf.read_text(encoding="utf-8")
            out_dir = root / "dist"
            expected = root / "expected.txt"
            expected.write_text("REPLACE_WITH_64_HEX_SHA256_FROM_KEYTOOL\n", encoding="utf-8")
            proc = run_cmd(
                [
                    "bash", str(PUBLISH), "--dry-run",
                    "--chromium-rev", REV,
                    "--version-file", str(vf),
                    "--expected-cert-file", str(expected),
                    "--out-dir", str(out_dir),
                ],
                env=clean_env(),
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            out = proc.stdout
            self.assertIn("[dry-run]", out)
            self.assertIn("versionCode=10000", out)
            self.assertIn("versionName=1.0.0-b31e66e8", out)
            self.assertIn("nextVersionCode=10001", out)
            self.assertIn("tag=polydact-b31e66e88d44", out)
            self.assertIn("polydact-browser-x64.apk", out)
            self.assertIn("polydact-build-info-x64.txt", out)
            self.assertIn("placeholder or invalid", out)
            self.assertIn("env POLYDACT_KEYSTORE_BASE64=unset", out)
            self.assertEqual(vf.read_text(encoding="utf-8"), before)
            self.assertFalse(out_dir.exists())

    def test_dry_run_reports_env_presence_but_not_values(self) -> None:
        secret_values = {
            "POLYDACT_KEYSTORE_BASE64": "c2VjcmV0LWJhc2U2NA==",
            "POLYDACT_KEYSTORE_PASSWORD": "secret-store-pass",
            "POLYDACT_KEY_ALIAS": "polydact-release",
            "POLYDACT_KEY_PASSWORD": "secret-key-pass",
            "POLYDACT_CERT_SHA256": ZERO_FP,
        }
        proc = run_cmd(
            ["bash", str(PUBLISH), "--dry-run", "--chromium-rev", REV],
            env=clean_env(**secret_values),
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        combined = proc.stdout + proc.stderr
        for key in secret_values:
            self.assertIn(f"env {key}=set", combined)
        for key in ("POLYDACT_KEYSTORE_BASE64", "POLYDACT_KEYSTORE_PASSWORD", "POLYDACT_KEY_PASSWORD"):
            self.assertNotIn(secret_values[key], combined)


class PublishRealPathMockTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = tempfile.TemporaryDirectory(prefix="publish-real-mock-")
        cls.root = Path(cls.tmp.name)
        openssl = shutil.which("openssl")
        if not openssl:
            raise unittest.SkipTest("openssl not available")
        cert = cls.root / "cert.pem"
        key = cls.root / "key.pem"
        proc = run_cmd(
            [
                openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", str(key), "-out", str(cert), "-days", "2",
                "-subj", "/CN=Polydact Test/OU=Android/O=Polydact/C=CN", "-sha256",
            ]
        )
        if proc.returncode != 0:
            raise AssertionError(proc.stderr)
        out = run_cmd([openssl, "x509", "-in", str(cert), "-noout", "-fingerprint", "-sha256"])
        cls.fp = out.stdout.strip().split("=", 1)[1].replace(":", "").lower()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.tmp.cleanup()

    def make_case(self) -> dict[str, object]:
        case_dir = Path(tempfile.mkdtemp(prefix="publish-case-", dir=self.root))
        runner_temp = case_dir / "runner-temp"
        runner_temp.mkdir()
        vf = case_dir / "version.properties"
        vf.write_text("versionCode=10000\nversionName=1.0.0-b31e66e8\n", encoding="utf-8")
        expected = case_dir / "expected.txt"
        expected.write_text(
            f"# test cert\nsha256={self.fp}\n", encoding="utf-8"
        )
        source_apk = case_dir / "source.apk"
        make_zip_apk(source_apk)
        apksigner = case_dir / "fake-apksigner"
        make_fake_apksigner(apksigner, self.fp)
        zipalign = case_dir / "fake-zipalign"
        make_fake_zipalign(zipalign)
        ks_pass = "unit-test-store-pass-9f3a"
        key_pass = "unit-test-key-pass-7c2b"
        ks_bytes = b"fake-pkcs12-keystore-placeholder-bytes"
        ks_b64 = base64.b64encode(ks_bytes).decode("ascii")
        env = clean_env(
            RUNNER_TEMP=str(runner_temp),
            POLYDACT_KEYSTORE_BASE64=ks_b64,
            POLYDACT_KEYSTORE_PASSWORD=ks_pass,
            POLYDACT_KEY_ALIAS="polydact-release",
            POLYDACT_KEY_PASSWORD=key_pass,
            POLYDACT_CERT_SHA256=self.fp,
        )
        return {
            "dir": case_dir,
            "runner_temp": runner_temp,
            "vf": vf,
            "expected": expected,
            "source_apk": source_apk,
            "apksigner": apksigner,
            "zipalign": zipalign,
            "ks_pass": ks_pass,
            "key_pass": key_pass,
            "ks_bytes": ks_bytes,
            "ks_b64": ks_b64,
            "env": env,
            "out": case_dir / "dist",
            "meta": case_dir / "publish-meta.env",
        }

    def run_publish(self, case: dict[str, object], extra: list[str] | None = None, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
        cmd = [
            "bash", str(PUBLISH),
            "--apk", str(case["source_apk"]),
            "--chromium-rev", REV,
            "--version-file", str(case["vf"]),
            "--expected-cert-file", str(case["expected"]),
            "--out-dir", str(case["out"]),
            "--repo-commit", "deadbeefcafebabe",
            "--run-id", "123456",
            "--source-run-id", "654321",
            "--apksigner", str(case["apksigner"]),
            "--zipalign", str(case["zipalign"]),
            "--meta-out", str(case["meta"]),
        ]
        if extra:
            cmd.extend(extra)
        return run_cmd(cmd, env=env if env is not None else case["env"])

    def test_real_path_with_mock_tools_stages_assets_without_leaking_secrets(self) -> None:
        case = self.make_case()
        vf_before = case["vf"].read_text(encoding="utf-8")
        proc = self.run_publish(case)
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        combined = proc.stdout + proc.stderr
        self.assertIn(self.fp, combined)
        for secret in (case["ks_pass"], case["key_pass"], case["ks_b64"], case["ks_bytes"].decode()):
            self.assertNotIn(secret, combined)

        # version.properties 不在签名脚本里回写（由 workflow 发布成功后 bump）
        self.assertEqual(case["vf"].read_text(encoding="utf-8"), vf_before)

        out: Path = case["out"]
        apk = out / "polydact-browser-x64.apk"
        sha_file = out / "polydact-browser-x64.apk.sha256"
        info = out / "polydact-build-info-x64.txt"
        self.assertTrue(apk.is_file())
        self.assertTrue(sha_file.is_file())
        self.assertTrue(info.is_file())
        apk_bytes = apk.read_bytes()
        apk_sha = sha256_bytes(apk_bytes)
        self.assertEqual(sha_file.read_text(encoding="utf-8").strip(), apk_sha)

        with zipfile.ZipFile(apk) as zf:
            names = set(zf.namelist())
        self.assertIn("AndroidManifest.xml", names)
        self.assertNotIn("META-INF/MANIFEST.MF", names)
        self.assertNotIn("META-INF/CERT.RSA", names)

        info_kv = parse_kv(info.read_text(encoding="utf-8"))
        self.assertEqual(info_kv["versionCode"], "10000")
        self.assertEqual(info_kv["versionName"], "1.0.0-b31e66e8")
        self.assertEqual(info_kv["chromium_rev"], REV)
        self.assertEqual(info_kv["commit"], "deadbeefcafebabe")
        self.assertEqual(info_kv["run_id"], "123456")
        self.assertEqual(info_kv["source_run_id"], "654321")
        self.assertEqual(info_kv["sha256"], apk_sha)
        self.assertEqual(info_kv["cert_sha256"], self.fp)
        self.assertEqual(info_kv["target"], "x64")
        self.assertEqual(info_kv["signing"], "release")

        meta_kv = parse_kv(Path(case["meta"]).read_text(encoding="utf-8"))
        self.assertEqual(meta_kv["tag"], "polydact-b31e66e88d44")
        self.assertEqual(meta_kv["version_code"], "10000")
        self.assertEqual(meta_kv["version_name"], "1.0.0-b31e66e8")
        self.assertEqual(meta_kv["apk_sha256"], apk_sha)
        self.assertEqual(meta_kv["cert_sha256"], self.fp)

        # trap 清理临时目录；keystore / 密码不得残留在 RUNNER_TEMP 或产物目录
        leftovers = list(Path(case["runner_temp"]).rglob("*"))
        self.assertEqual(leftovers, [])
        for f in out.iterdir():
            data = f.read_bytes()
            self.assertNotIn(case["ks_bytes"], data)
            self.assertNotIn(case["ks_pass"].encode(), data)
            self.assertNotIn(case["key_pass"].encode(), data)

    def test_mismatch_fails_before_staging_assets(self) -> None:
        case = self.make_case()
        case["expected"].write_text(f"{ZERO_FP}\n", encoding="utf-8")
        proc = self.run_publish(case)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("mismatch", proc.stderr)
        self.assertFalse(Path(case["out"]).exists())
        self.assertEqual(list(Path(case["runner_temp"]).rglob("*")), [])
        self.assertNotIn(case["ks_pass"], proc.stderr + proc.stdout)

    def test_placeholder_expected_fails_early(self) -> None:
        case = self.make_case()
        case["expected"].write_text("REPLACE_WITH_64_HEX_SHA256_FROM_KEYTOOL\n", encoding="utf-8")
        env = dict(case["env"])
        for key in list(env):
            if key.startswith("POLYDACT_"):
                env.pop(key)
        proc = self.run_publish(case, env=env)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("expected-cert-sha256.txt", proc.stderr)
        self.assertFalse(Path(case["out"]).exists())
        self.assertEqual(list(Path(case["runner_temp"]).rglob("*")), [])

    def test_missing_secret_fails_without_echoing_values(self) -> None:
        case = self.make_case()
        env = dict(case["env"])
        env["POLYDACT_KEY_PASSWORD"] = ""
        proc = self.run_publish(case, env=env)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("POLYDACT_KEY_PASSWORD", proc.stderr)
        self.assertNotIn(case["ks_pass"], proc.stderr + proc.stdout)
        self.assertFalse(Path(case["out"]).exists())
        self.assertEqual(list(Path(case["runner_temp"]).rglob("*")), [])

    def test_cert_secret_mismatch_fails(self) -> None:
        case = self.make_case()
        env = dict(case["env"])
        env["POLYDACT_CERT_SHA256"] = ZERO_FP
        proc = self.run_publish(case, env=env)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("POLYDACT_CERT_SHA256", proc.stderr)
        self.assertFalse(Path(case["out"]).exists())
        self.assertEqual(list(Path(case["runner_temp"]).rglob("*")), [])


if __name__ == "__main__":
    unittest.main()
