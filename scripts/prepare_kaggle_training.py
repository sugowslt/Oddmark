"""Generate a disarmed, one-domain/one-candidate Kaggle training notebook."""
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def build(destination):
    destination = Path(destination)
    if destination.exists():
        raise FileExistsError('Preserve existing training notebook')
    registry = json.loads((ROOT/'data/work-state/kaggle-training-20261017/inputs/training-inputs.json').read_text(encoding='utf-8'))
    verified = json.loads((ROOT/'data/work-state/kaggle-setup-20261017/batch-preflight-verified.json').read_text(encoding='utf-8'))
    expected_environment = verified['report']['TabM_next_update']['environment']
    notebook = json.loads((ROOT/'notebooks/oddmark_kaggle_setup.ipynb').read_text(encoding='utf-8'))
    cells = [notebook['cells'][0], *notebook['cells'][1:3]]
    cells[0]['source'] = ['# Oddmark: controlled TabM training\n\n',
        'Private, free-T4 training. One domain and one A/B/C candidate per run; at most 1,200 seconds of training-loop budget. Validation, checkpointing and packaging can add overhead.\n\n',
        'Fit uses every registered fit row. Only development selects checkpoints. Calibration/evaluation row arrays and old model weights are absent. Original contract metadata retains holdout parity probes; the trainer does not use them.\n\n',
        'Attach the verified code dataset and the approved private input dataset. Financial data transfer to Kaggle must be approved before upload. RUN_TRAINING defaults to False. No paid fallback, Drive connection or automatic job scheduling.\n']
    def code(text):
        cells.append({'cell_type':'code','metadata':{},'execution_count':None,'outputs':[], 'source':text.splitlines(keepends=True)})
    source = (ROOT/'scripts/kaggle_goal_inputs.py').read_bytes()
    code("import hashlib\nhelper = "+repr(source)+"\nassert hashlib.sha256(helper).hexdigest() == "+repr(hashlib.sha256(source).hexdigest())+
         "\nhelper_path=CODE/'kaggle_goal_inputs.py'\nif helper_path.exists():\n    assert helper_path.read_bytes()==helper\nelse:\n    with helper_path.open('xb') as f:f.write(helper)\nfrom kaggle_goal_inputs import verify_mount\n")
    code("DOMAIN = 'bank'  # bank or card\nCANDIDATE = 'A'  # A, B or C\nRUN_TRAINING = False\nMAX_SECONDS = 1200\nRESUME_ARCHIVE = None  # Exact approved input ZIP filename for a later chunk\nRESUME_SHA256 = None  # SHA-256 from the preceding verified checkpoint receipt\n")
    verify = '''from pathlib import Path
import json,uuid,platform,importlib.metadata
import numpy as np
from colab_data_bundle import DatasetBundle
REGISTRY = __REGISTRY__
EXPECTED_ENVIRONMENT = __ENVIRONMENT__
VERIFIED_INPUTS = {}
for domain,registered in REGISTRY['packages'].items():
    manifests=[p for p in Path('/kaggle/input').rglob('goal-input-manifest.json')
               if hashlib.sha256(p.read_bytes()).hexdigest()==registered['manifest_sha256']]
    if len(manifests)!=1:
        raise ValueError('Attach exactly one approved matching '+domain+' input dataset')
    inputs,manifest=verify_mount(manifests[0].parent,registered['manifest_sha256'],domain)
    bundle=DatasetBundle(inputs/'bundle');parity_rows=0
    for split in ('fit','development'):
        probe=bundle.contract['parity_probes'][split];arrays=bundle.arrays(split)
        try:
            num,cat=bundle.pre.transform_encoded(arrays['x_num'][probe['indices']],arrays['x_cat'][probe['indices']])
            np.testing.assert_array_equal(num,np.asarray(probe['numerical'],np.float32))
            np.testing.assert_array_equal(cat,np.asarray(probe['categorical'],np.int64))
            parity_rows+=len(probe['indices'])
        finally:
            for array in arrays.values():array._mmap.close()
    VERIFIED_INPUTS[domain]={'manifest_sha256':registered['manifest_sha256'],'verified_members':len(manifest['files']),
        'split_rows':manifest['split_rows'],'parity_rows':parity_rows,'max_preprocessing_difference':0,
        'numerical_inputs_with_masks':bundle.contract['numerical_width_with_masks'],
        'categorical_inputs':len(bundle.pre.categorical_names),'row_arrays_used':['fit','development']}
validation={'status':'passed','domains':VERIFIED_INPUTS,'financial_model_fits':0,
    'calibration_or_evaluation_row_arrays_accessed':False,'training_enabled':RUN_TRAINING,
    'python':platform.python_version(),'packages':{n:importlib.metadata.version(n) for n in ('numpy','torch','tabm','rtdl-num-embeddings','catboost')},
    'run_type':__import__('os').environ.get('KAGGLE_KERNEL_RUN_TYPE')}
validation_path=Path('/kaggle/working/oddmark')/('input-validation-'+uuid.uuid4().hex[:8]+'.json')
validation_path.parent.mkdir(parents=True,exist_ok=True)
validation_path.write_text(json.dumps(validation,indent=2)+'\\n')
print('KAGGLE_GOAL_INPUT_VALIDATION',json.dumps(validation))
print('INPUT_VALIDATION_FILE',str(validation_path))
'''.replace('__REGISTRY__',repr(registry)).replace('__ENVIRONMENT__',repr(expected_environment))
    code(verify)
    run = '''from pathlib import Path
import json,uuid
if not RUN_TRAINING:
    print('DISARMED: input verification only; no model fitted.')
else:
    from train_tabm_colab import environment
    from train_tabm_goal_colab import train,restore_goal_archive
    if DOMAIN not in ('card','bank') or CANDIDATE not in ('A','B','C') or not 30 <= MAX_SECONDS <= 1200:
        raise ValueError('Invalid bounded experiment configuration')
    if environment()!=EXPECTED_ENVIRONMENT:
        raise RuntimeError('Verified Kaggle environment changed; review before training')
    if set(VERIFIED_INPUTS)!=set(REGISTRY['packages']):
        raise RuntimeError('Both input checks must pass before training')
    registered=REGISTRY['packages'][DOMAIN]
    manifests=[p for p in Path('/kaggle/input').rglob('goal-input-manifest.json')
               if hashlib.sha256(p.read_bytes()).hexdigest()==registered['manifest_sha256']]
    if len(manifests)!=1:
        raise ValueError('Attach exactly one approved matching domain input dataset')
    work=Path('/kaggle/working/oddmark')/('goal-'+DOMAIN+'-'+CANDIDATE+'-'+uuid.uuid4().hex[:8])
    inputs,_=verify_mount(manifests[0].parent,registered['manifest_sha256'],DOMAIN)
    output=work/'model'
    if RESUME_ARCHIVE is not None:
        if '/' in RESUME_ARCHIVE or chr(92) in RESUME_ARCHIVE or not RESUME_ARCHIVE.endswith('.zip') or not RESUME_SHA256:
            raise ValueError('Exact checkpoint filename and verified SHA-256 required')
        archives=list(Path('/kaggle/input').rglob(RESUME_ARCHIVE))
        if len(archives)!=1:
            raise ValueError('Attach exactly one matching checkpoint archive')
        restore_goal_archive(archives[0],RESUME_SHA256,output)
    report=train(inputs/'bundle',inputs/'prior/reference',inputs/'experiment-plan.json',output,CANDIDATE,max_seconds=MAX_SECONDS)
    print('CONTROLLED_TRAINING_STATUS',report['status'],json.dumps(report['cursor']))
'''
    code(run)
    for i, c in enumerate(cells):
        c['id']='fraud-kaggle-goal-'+str(i)
        if c['cell_type']=='code':
            compile(''.join(c['source']),c['id'],'exec')
    notebook['cells']=cells
    destination.parent.mkdir(parents=True,exist_ok=True)
    destination.write_text(json.dumps(notebook,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    return {'notebook':str(destination),'sha256':hashlib.sha256(destination.read_bytes()).hexdigest(),
            'code_cells_syntax_passed':6,'RUN_TRAINING_default':False,'financial_fits':0,'uploaded':False,
            'helper_sha256':hashlib.sha256(source).hexdigest(),'expected_environment':expected_environment}


if __name__ == '__main__':
    print(json.dumps(build(ROOT/'notebooks/oddmark_kaggle_train.ipynb'),indent=2))
