"""Deterministic Android version for workspace releases and their RCs."""
import pathlib
import re
import tomllib

workspace = pathlib.Path(__file__).resolve().parents[1]
version = tomllib.loads((workspace / 'Cargo.toml').read_text())['workspace']['package']['version']
match = re.fullmatch(r'(0|[1-9]\d?)\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})(?:-rc\.([1-9]\d?))?', version)
if not match:
    raise SystemExit('Unsupported Android version')
major, minor, patch, rc = map(int, match.groups('99'))
code = ((major * 1000 + minor) * 1000 + patch) * 100 + rc
if code > 2100000000 or ('-' in version and rc == 99):
    raise SystemExit('Android versionCode overflow or reserved release number')
print(version, code)
