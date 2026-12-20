"""Build an allowlisted code-only Kaggle preflight bundle and importable notebook."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile
from train_tabm_goal_colab import source_names

ROOT = Path(__file__).resolve().parents[1]
FILES = [*source_names(), 'smoke_tabm_goal_colab.py', 'smoke_tabm_goal_loop.py', 'kaggle_setup_runtime.py',
         'test_tabm_goal_policy.py', 'test_tabm_goal_archive.py']


def digest(data):
    return hashlib.sha256(data).hexdigest()


def build(destination, notebook):
    destination, notebook = Path(destination), Path(notebook)
    if destination.exists() or notebook.exists():
        raise FileExistsError('Use new paths; preserve existing setup files')
    payload = {name: (ROOT/'scripts'/name).read_bytes() for name in FILES}
    if len(FILES) != len(set(FILES)) or any(Path(n).name != n or not n.endswith('.py') for n in FILES):
        raise ValueError('Explicit Python source allowlist required')
    manifest = {'version': 'fraud-kaggle-setup-code-v1', 'financial_data_included': False, 'model_weights_included': False,
                'files': {n: {'bytes': len(data), 'sha256': digest(data)} for n, data in payload.items()}}
    manifest_bytes = (json.dumps(manifest, sort_keys=True, indent=2)+'\n').encode()
    destination.mkdir(parents=True)
    archive = destination/'oddmark-kaggle-setup-code-v1.zip'
    with zipfile.ZipFile(archive, 'x', zipfile.ZIP_DEFLATED, compresslevel=1) as z:
        for name, data in payload.items():
            z.writestr(name, data)
        z.writestr('package-manifest.json', manifest_bytes)
    archive_digest = digest(archive.read_bytes())
    loader = '''from pathlib import Path
import hashlib,json,sys,zipfile
if not Path('/kaggle/working').is_dir():
    raise RuntimeError('This notebook must run on Kaggle.')
EXPECTED = __EXPECTED__
ZIP_SHA256 = '__ZIP_SHA__'
MANIFEST_SHA256 = '__MANIFEST_SHA__'
filename = 'oddmark-kaggle-setup-code-v1.zip'
archives = list(Path('/kaggle/input').rglob(filename))
if not archives:
    archives = list(Path('/kaggle/input').rglob('*-kaggle-setup-code-v1.zip'))
manifests = list(Path('/kaggle/input').rglob('package-manifest.json'))
if len(archives) == 1:
    data = archives[0].read_bytes()
    assert hashlib.sha256(data).hexdigest() == ZIP_SHA256, 'Code ZIP differs'
    with zipfile.ZipFile(archives[0]) as z:
        assert len(z.namelist()) == len(EXPECTED)+1
        assert set(z.namelist()) == {*EXPECTED,'package-manifest.json'}
        content = {n:z.read(n) for n in z.namelist()}
elif not archives:
    matching = [p for p in manifests if hashlib.sha256(p.read_bytes()).hexdigest() == MANIFEST_SHA256]
    assert len(matching) == 1, 'Attach the code-only private dataset first'
    source = matching[0].parent
    content = {n:(source/n).read_bytes() for n in [*EXPECTED,'package-manifest.json']}
else:
    raise RuntimeError('Attach exactly one registered setup code bundle')
assert hashlib.sha256(content['package-manifest.json']).hexdigest() == MANIFEST_SHA256
for name, item in EXPECTED.items():
    assert len(content[name]) == item['bytes'] and hashlib.sha256(content[name]).hexdigest() == item['sha256']
CODE = Path('/kaggle/working/oddmark')/('setup-code-'+MANIFEST_SHA256[:12])
CODE.mkdir(parents=True,exist_ok=True)
for name, data in content.items():
    target = CODE/name
    if target.exists():
        assert target.read_bytes() == data, 'Preserve existing code; start a fresh session'
    else:
        with target.open('xb') as f:f.write(data)
for name in EXPECTED:
    module = sys.modules.get(Path(name).stem)
    if module is not None and Path(module.__file__).resolve().parent != CODE.resolve():
        raise RuntimeError('Prior source imported; start a fresh session before running')
sys.path.insert(0,str(CODE))
print('SETUP_CODE_VERIFIED',len(EXPECTED),'files; financial data and model weights absent')
'''.replace('__EXPECTED__', repr(manifest['files'])).replace('__ZIP_SHA__', archive_digest).replace('__MANIFEST_SHA__', digest(manifest_bytes))
    dependency_cell = "import kaggle_setup_runtime as setup\nprint('PINNED_PACKAGES',setup.dependencies())\n"
    tests_cell = "import subprocess,sys\nsubprocess.run([sys.executable,'-m','unittest','discover','-s',str(CODE),'-p','test_tabm_goal_*.py','-v'],check=True)\n"
    run_cell = "receipt = setup.run(output_root=CODE.parent)\nprint(receipt)\n"
    def md(text):
        return {'cell_type': 'markdown', 'metadata': {}, 'source': text.splitlines(keepends=True)}
    def code(text):
        return {'cell_type': 'code', 'execution_count': None, 'metadata': {}, 'outputs': [], 'source': text.splitlines(keepends=True)}
    n = {'nbformat': 4, 'nbformat_minor': 5, 'metadata': {'kernelspec': {'display_name': 'Python 3', 'language': 'python', 'name': 'python3'}},
         'cells': [md('# Oddmark: Kaggle setup\n\nSynthetic environment and checkpoint verification only. No financial data, financial model fitting, Drive connection, billing configuration, or paid APIs.\n\nKeep both notebook and attached code dataset private. Select the free T4 accelerator in Kaggle settings. Attach the matching code bundle as input. Run from the first cell; stop on any error.\n'),
                   code(loader), code(dependency_cell), code(tests_cell), code(run_cell),
                   md('Successful output contains the measured environment, three next-update restoration checks, six synthetic full-loop/ZIP restoration comparisons, and a CatBoost GPU save/load check.\n\nUse Save Version → Save & Run All for a fresh batch session. Download the resulting ZIP from the output files. Passing this setup does not establish fraud-detection performance or authorize uploading financial data.\n')]}
    for i, cell in enumerate(n['cells']):
        cell['id'] = 'fraud-kaggle-setup-'+str(i)
        if cell['cell_type'] == 'code':
            compile(''.join(cell['source']), 'notebook-cell-'+str(i), 'exec')
    notebook.parent.mkdir(parents=True, exist_ok=True)
    notebook.write_text(json.dumps(n, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    receipt = {'archive': str(archive), 'archive_sha256': archive_digest, 'archive_bytes': archive.stat().st_size,
               'manifest_sha256': digest(manifest_bytes), 'source_files': list(payload), 'financial_data_included': False,
               'model_weights_included': False, 'notebook': str(notebook), 'notebook_sha256': digest(notebook.read_bytes()),
               'code_cells_syntax_passed': 4, 'GPU_execution_performed': False}
    (destination/'setup-package.json').write_text(json.dumps(receipt, indent=2)+'\n')
    return receipt


if __name__ == '__main__':
    p = argparse.ArgumentParser();p.add_argument('--output', type=Path, required=True);p.add_argument('--notebook', type=Path, required=True)
    a = p.parse_args();print(json.dumps(build(a.output, a.notebook), indent=2))
