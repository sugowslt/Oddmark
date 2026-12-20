"""Record bounded C2 tests and verify export/package contracts without fitting."""
from __future__ import annotations
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import platform
import sys
import unittest

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
STATE_DIR = ROOT/'data/work-state/colab-c2-source-audit-20261015'


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream,'sha256').hexdigest()


def run_tests():
    suite = unittest.TestSuite()
    for pattern in ('test_tabular_preprocessing.py','test_transaction_history_features.py','test_build_colab_data.py'):
        suite.addTests(unittest.defaultTestLoader.discover(str(ROOT/'scripts'),pattern=pattern))
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    report = {'tests':result.testsRun,'failures':len(result.failures),'errors':len(result.errors),
              'skipped':len(result.skipped),'passed':result.testsRun-len(result.failures)-len(result.errors)-len(result.skipped),
              'python':platform.python_version(),'numpy':np.__version__,'platform':platform.platform(),
              'recorded_at_utc':datetime.now(timezone.utc).isoformat()}
    (STATE_DIR/'checks.json').write_text(json.dumps(report,indent=2)+'\n',encoding='utf-8')
    if not result.wasSuccessful():
        raise RuntimeError('C2 tests failed')
    return report


def verify(export_root, bundle_root):
    initial = json.loads((STATE_DIR/'initial-input-contract.json').read_text(encoding='utf-8'))
    datasets = {}
    for domain in ('card','bank'):
        manifest_path = export_root/domain/'manifest.json'
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
        if manifest['status'] != 'complete' or manifest['financial_model_fits'] != 0:
            raise ValueError('Incomplete feature export')
        info = manifest['variants']['retained']['splits']
        expected = initial['domains'][domain]['splits_before_any_duplicate_policy']
        for split, item in info.items():
            source = expected['retrospective_evaluation' if split=='evaluation' else split]
            if (item['rows'],item['positives']) != (source['rows'],source['positives']):
                raise ValueError('Export lost or reassigned source rows/targets')
        for variant, variant_info in manifest['variants'].items():
            if any(not v['finite_transformed_values'] for v in variant_info['validation'].values()):
                raise ValueError('Not all feature matrices were validated')
        datasets[domain] = {'manifest':str(manifest_path.relative_to(ROOT)).replace('\\','/'),
                            'sha256':sha(manifest_path),'source_rows':manifest['source_rows'],
                            'observable_merged_rows':manifest['observable_merged_rows'],
                            'numerical_features':manifest['numerical_width_before_masks'],
                            'categorical_features':len(manifest['categorical_names']),
                            'export_elapsed_seconds':manifest['elapsed_seconds']}
    index = json.loads((bundle_root/'bundle-index.json').read_text(encoding='utf-8'))
    if {(b['domain'],b['variant']) for b in index['bundles']} != {('card','retained'),('bank','retained'),('bank','merged')}:
        raise ValueError('Expected all three input bundles')
    verifications = []
    for item in index['bundles']:
        proof = bundle_root/(Path(item['file']).stem+'-local-validation.json')
        record = json.loads(proof.read_text(encoding='utf-8'))
        if record['status'] != 'validated' or record['max_numerical_difference'] != 0.:
            raise ValueError('Bundle reload validation failed')
        if record['archive_sha256'] != item['sha256'] or record['split_rows'] != item['split_rows']:
            raise ValueError('Archive validation belongs to another artifact')
        verifications.append(record)
    current_path = ROOT/'data/work-state/colab-retraining-current.json'
    state = json.loads(current_path.read_text(encoding='utf-8'))
    changed = [name for name, expected_hash in state['existing_modified_files_sha256'].items() if sha(ROOT/name) != expected_hash]
    if changed:
        raise ValueError('Pre-existing user changes differ from the initial preserved hashes: '+repr(changed))
    tests = json.loads((STATE_DIR/'checks.json').read_text(encoding='utf-8'))
    report = {'status':'C2_local_preparation_complete','datasets':datasets,'tests':tests,
              'bundle_validations':verifications,'financial_model_fits':0,
              'colab_financial_data_uploaded':False,'colab_import_validation_executed':False,
              'preexisting_modified_files_preserved':True,'drive_permissions_granted':False,
              'paid_services_used':False,'independent_real_fraud_validation':False,
              'remaining':'C3: manual bundle upload, actual Colab import parity, T4 profiling, TabM fits and checkpoint download/reupload.'}
    report['cloud_import_blocker'] = {
        'status':'unresolved_after_authorized_page_refresh',
        'message':'Colab output JavaScript did not load; possible expired login or third-party cookie restriction. Cause not confirmed.',
        'dataset_uploaded':False,'cookie_settings_changed':False,'additional_account_permissions_granted':False,
        'evidence':'data/work-state/colab-c2-source-audit-20261015/execution-incidents.json'}
    cookie_verification = STATE_DIR/'cookie-widget-verification.json'
    if cookie_verification.exists():
        report['cloud_import_blocker'] = json.loads(cookie_verification.read_text(encoding='utf-8'))
    (STATE_DIR/'C2-completion.json').write_text(json.dumps(report,indent=2)+'\n',encoding='utf-8')
    state.update(current_stage='C2',stage_status='completed_local_preparation',next_stage='C3',
                 completed_stages=['C1','C2'],financial_model_fits=0,drive_mounted=False,
                 recorded_at_kst=datetime.now(timezone.utc).astimezone().isoformat(),
                 resume_action=report['remaining']+' Do not repeat the completed source audit/export. Keep no-Drive/manual transfer and free-only limits. No commit/push without request.')
    state['c2_complete'] = {'report':'data/work-state/colab-c2-source-audit-20261015/C2-completion.json',
                            'export_root':str(export_root.relative_to(ROOT)).replace('\\','/'),
                            'bundle_index':str((bundle_root/'bundle-index.json').relative_to(ROOT)).replace('\\','/'),
                            'notebook':'notebooks/oddmark_colab_data.ipynb',
                            'cloud_upload_and_parity_still_required_in_C3':True}
    state['c2_execution'] = {'status':'completed_local_preparation','card_export_complete':True,
                             'bank_export_complete':True,'bank_export_running':False,
                             'financial_model_fits':0,'colab_financial_data_uploaded':False,
                             'colab_import_blocker':report['cloud_import_blocker']}
    current_path.write_text(json.dumps(state,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    return report


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--tests-only',action='store_true')
    parser.add_argument('--export',dest='export_root',type=Path)
    parser.add_argument('--bundles',type=Path)
    args = parser.parse_args()
    print(json.dumps(run_tests()))
    if not args.tests_only:
        print(json.dumps(verify(args.export_root.resolve(),args.bundles.resolve())))
