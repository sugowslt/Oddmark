"""Finish C2 packages serially, preserving and reusing verified artifacts."""
from __future__ import annotations
import argparse
import ast
import json
from pathlib import Path
import zipfile

from colab_data_bundle import build_bundle, extract_verified, sha, write_json, ROOT
from make_colab_data_notebook import build as build_notebook
from verify_colab_c2 import run_tests, verify


def prepare(export_root, output_root, validation_root):
    bundles = []
    for domain, variant in [('card','retained'),('bank','retained'),('bank','merged')]:
        stem = f'fraud-{domain}-{variant}-v2'
        archive, sidecar = output_root/(stem+'.zip'), output_root/(stem+'.json')
        proof = output_root/(stem+'-local-validation.json')
        if archive.exists():
            item = json.loads(sidecar.read_text(encoding='utf-8'))
            if sha(archive) != item['sha256']:
                raise ValueError('Existing bundle changed; preserve and inspect it')
            with zipfile.ZipFile(archive) as package:
                contract = json.loads(package.read('bundle.json'))
            for name in ('tabular_preprocessing.py','transaction_history_features.py','colab_data_bundle.py'):
                if contract['files']['runtime/'+name]['sha256'] != sha(ROOT/'scripts'/name):
                    raise ValueError('Existing bundle code is stale; preserve it before rebuilding')
        else:
            item = build_bundle(export_root,domain,variant,output_root)
        if proof.exists():
            record = json.loads(proof.read_text(encoding='utf-8'))
            if record['archive_sha256'] != item['sha256'] or record['status'] != 'validated':
                raise ValueError('Existing validation does not match this bundle')
        else:
            record = extract_verified(archive,validation_root/f'{domain}-{variant}',item['sha256'])
            record['archive_sha256'] = item['sha256']
            write_json(proof,record)
        bundles.append(item)
        print(json.dumps({'domain':domain,'variant':variant,'bytes':item['bytes'],'status':record['status']}),flush=True)
    index = output_root/'bundle-index.json'
    write_json(index,{'bundles':bundles,'paid_services_used':False,'drive_required':False})
    notebook_path = ROOT/'notebooks/oddmark_colab_data.ipynb'
    notebook_info = build_notebook(index,notebook_path)
    notebook = json.loads(notebook_path.read_text(encoding='utf-8'))
    for cell in notebook['cells']:
        if cell['cell_type']=='code':
            ast.parse(''.join(cell['source']))
    run_tests()
    report = verify(export_root,output_root)
    report['notebook'] = notebook_info
    report['notebook_sha256'] = sha(notebook_path)
    report['notebook_code_cells_compile'] = True
    write_json(ROOT/'data/work-state/colab-c2-source-audit-20261015/C2-completion.json',report)
    print(json.dumps({'status':report['status'],'tests':report['tests'],
                      'total_bundle_bytes':sum(item['bytes'] for item in bundles),
                      'notebook_code_cells_compile':True}),flush=True)


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--export',dest='export_root',required=True,type=Path)
    parser.add_argument('--output',required=True,type=Path)
    parser.add_argument('--validation',required=True,type=Path)
    args = parser.parse_args()
    prepare(args.export_root.resolve(),args.output.resolve(),args.validation.resolve())
