from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import zipfile

BASE = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description='Build Xiaomi HyperOS 4 removable eSIM module')
parser.add_argument('--output-dir', type=Path, default=BASE.parents[1] / 'outputs')
parser.add_argument('--debug', action='store_true',
                    help='package the debug APKs (assembleDebug) instead of the R8 release APKs (assembleRelease)')
ARGS = parser.parse_args()
OUT = ARGS.output_dir.resolve()
MOD = BASE / 'module'
MODULE_SRC = BASE / 'module_src'
PREBUILT_LPA = BASE / 'prebuilt/MIUIEsimLPA.apk'
BUILD_TYPE = 'debug' if ARGS.debug else 'release'
COMPAT_APK = BASE / f'probe/app/build/outputs/apk/{BUILD_TYPE}/app-arm64-v8a-{BUILD_TYPE}.apk'
if not COMPAT_APK.is_file():
    # The module ships the arm64-v8a APK of the ABI split.
    # An unsigned release build is named *-release-unsigned.apk: release needs the signing key.
    parser.error(f'{COMPAT_APK} not found. Run "gradle -p probe assemble{BUILD_TYPE.capitalize()}" first'
                 + ('' if ARGS.debug else ' with the signing key configured') + '.')

metadata = json.loads((COMPAT_APK.parent / 'output-metadata.json').read_text())
arm64 = next(item for item in metadata['elements']
             if any(f['value'] == 'arm64-v8a' for f in item['filters']))
VERSION_NAME = arm64['versionName']
VERSION_CODE = int(arm64['versionCode'])
if os.environ.get('BUILD_VERSION_CODE') and VERSION_CODE != int(os.environ['BUILD_VERSION_CODE']):
    parser.error('APK version code does not match BUILD_VERSION_CODE')

OUT.mkdir(parents=True, exist_ok=True)
if MOD.exists():
    shutil.rmtree(MOD)
MOD.mkdir(parents=True, exist_ok=True)


def copy_module_source() -> None:
    """Copies module_src, the module's own files, with the version filled in."""
    for source in sorted(MODULE_SRC.rglob('*')):
        if not source.is_file() or source.name == '.DS_Store':
            continue
        content = source.read_text(encoding='utf-8')
        content = content.replace('@VERSION_NAME@', VERSION_NAME)
        content = content.replace('@VERSION_CODE@', str(VERSION_CODE))
        target = MOD / source.relative_to(MODULE_SRC)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content.replace('\r\n', '\n'), encoding='utf-8', newline='\n')


copy_module_source()

# Root managers look for updates here. The address is that of the repository that runs the CI
# build (the fork or upstream); a local build has no update address.
repository = os.environ.get('GITHUB_REPOSITORY')
if repository:
    with (MOD / 'module.prop').open('a', encoding='utf-8', newline='\n') as prop:
        prop.write(f'updateJson=https://github.com/{repository}/releases/latest/download/update.json\n')

lpa_target = MOD / 'system/product/priv-app/MIUIEsimLPA/MIUIEsimLPA.apk'
lpa_target.parent.mkdir(parents=True, exist_ok=True)
shutil.copy2(PREBUILT_LPA, lpa_target)
shutil.copy2(COMPAT_APK, MOD / 'compat.apk')

zip_path = OUT / f'XiaomiEsimLPA-HyperOS4-v{VERSION_NAME}.zip'
with zipfile.ZipFile(zip_path, 'w', zipfile.ZIP_DEFLATED) as zf:
    for p in sorted(MOD.rglob('*')):
        if p.is_file():
            zf.write(p, p.relative_to(MOD).as_posix())

print('LPA SHA256', hashlib.sha256(lpa_target.read_bytes()).hexdigest())
print(zip_path)
