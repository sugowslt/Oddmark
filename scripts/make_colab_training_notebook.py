"""Build the manual-upload, no-Drive C3 TabM training notebook."""
from __future__ import annotations
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def build():
    notebook = json.loads((ROOT/'notebooks/oddmark_colab_data.ipynb').read_text(encoding='utf-8'))
    cells = notebook['cells'][:2]
    cells[0]['source'] = [
        '# Oddmark — TabM 학습\n\n',
        '무료 T4 런타임을 선택합니다. Drive·유료 서비스는 사용하지 않습니다.\n\n',
        'Colab 왼쪽 **파일 → 세션 저장소에 업로드**에서 준비한 retained ZIP을 올립니다.\n',
        '아래 `DOMAIN`은 카드 `card`, 이체 `bank` 중 하나를 지정합니다.\n',
        '해시·전처리 검증 후 지정된 과거 학습 행 전체를 순회합니다. 개발 구간만 조기 종료에 사용합니다.\n',
        '각 실행은 최대 20분이며, 미완료면 저장 위치에서 재개합니다. 실행 후 체크포인트를 내려받으세요.\n',
        '무료 런타임 종료 시 `/content` 파일은 사라질 수 있습니다. 파일 다운로드 전에는 보존됐다고 볼 수 없습니다.\n',
        '개발 성능은 최종 평가나 실제 금융 사기 탐지 성능을 뜻하지 않습니다.\n']

    def cell(source):
        cells.append({'cell_type':'code', 'id':f'fraud-c3-{len(cells):02d}', 'metadata':{},
                      'source':source.splitlines(keepends=True), 'execution_count':None, 'outputs':[]})

    select = ("from google.colab import files\nDOMAIN = 'card'  # card 또는 bank\n"
              "archive = Path('/content')/f'fraud-{DOMAIN}-retained-v2.zip'\n"
              "if not archive.exists():\n    archive = Path('/content/fraud-c2-upload')/archive.name\n"
              "if archive.name not in EXPECTED or not archive.is_file():\n    raise ValueError('승인된 ZIP을 파일 패널에 올려주세요.')\n"
              "print(archive.name, archive.stat().st_size, 'bytes')\n")
    cell(select)
    cell("import numpy as np, platform\nfrom colab_data_bundle import DatasetBundle, sha\n"
         "from datetime import datetime, timezone\n"
         "if sha(archive) != EXPECTED[archive.name]:\n    raise ValueError('업로드 ZIP 해시가 다릅니다.')\n"
         "destination = Path('/content/fraud-c2-data')/archive.stem\n"
         "if destination.exists():\n"
         "    bundle = DatasetBundle(destination)\n"
         "    for name, item in bundle.contract['files'].items():\n"
         "        if sha(destination/name) != item['sha256']:\n            raise ValueError('기존 입력 파일 해시가 다릅니다.')\n"
         "    report = bundle.validate_parity()\n"
         "else:\n    report = extract_verified(archive, destination, EXPECTED[archive.name])\n"
         "report.update(archive_sha256=EXPECTED[archive.name], python=platform.python_version(),\n"
         "              numpy=np.__version__, recorded_at_utc=datetime.now(timezone.utc).isoformat())\n"
         "report_path = Path('/content')/(archive.stem+'-colab-validation.json')\n"
         "write_json(report_path, report)\nprint(json.dumps(report, indent=2))\n")
    bootstrap = "import subprocess, sys\nsubprocess.check_call([sys.executable, '-m', 'pip', '-q', 'install', 'tabm==0.0.3', 'rtdl-num-embeddings==0.0.12'])\n"
    for name in ('tabm_training_state.py', 'train_tabm_colab.py'):
        source = (ROOT/'scripts'/name).read_text(encoding='utf-8')
        bootstrap += f"(CODE/{name!r}).write_text({source!r}, encoding='utf-8')\n"
    bootstrap += "from train_tabm_colab import train, restore_training_archive\nprint('TabM 학습 코드 준비 완료')\n"
    cell(bootstrap)
    run = ("# 재실행하면 같은 폴더의 체크포인트에서 재개합니다.\n"
           "result = train(destination, Path('/content/fraud-c3')/DOMAIN, max_seconds=1200)\n"
           "print(json.dumps(result['report'], ensure_ascii=False, indent=2))\n")
    cell(run)
    cell("files.download(result['archive'])\n")
    notebook['cells'] = cells
    notebook['metadata']['accelerator'] = 'GPU'
    notebook['metadata'].setdefault('colab', {})['gpuType'] = 'T4'
    target = ROOT/'notebooks/oddmark_colab_train.ipynb'
    target.write_text(json.dumps(notebook, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    work = ROOT/'data/work-state/colab-c3-20261015'
    work.mkdir(parents=True, exist_ok=True)
    (work/'trainer-bootstrap-cell.py').write_text(bootstrap, encoding='utf-8')
    (work/'trainer-run-cell.py').write_text(run, encoding='utf-8')
    print(json.dumps({'notebook':str(target), 'cells':len(cells), 'drive':False, 'paid':False}))


if __name__ == '__main__':
    build()
