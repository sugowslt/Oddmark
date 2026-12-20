"""Build a no-Drive, no-training Colab input validation notebook."""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def build(index_path, destination):
    index = json.loads(Path(index_path).read_text(encoding='utf-8'))
    expected = {item['file']:item['sha256'] for item in index['bundles']}
    sources = {name:(ROOT/'scripts'/name).read_text(encoding='utf-8')
               for name in ('tabular_preprocessing.py','colab_data_bundle.py')}
    cells = []
    def cell(kind, source):
        item = {'cell_type':kind,'id':f'fraud-c2-{len(cells):02d}', 'metadata':{},
                'source':source.splitlines(keepends=True)}
        if kind=='code':
            item.update(execution_count=None, outputs=[])
        cells.append(item)
    cell('markdown', '# Oddmark — 학습 입력 검증\n\n'
         '무료 Colab의 **CPU 런타임**으로 실행합니다. 이 노트북은 모델을 학습하지 않습니다.\n'
         'Drive 연결·계정 권한·외부 API·유료 자원을 사용하지 않습니다.\n\n'
         '1. 아래 업로드 셀에서 준비한 ZIP 한 개를 선택합니다. 원본 CSV는 업로드하지 않습니다.\n'
         '2. 파일 해시, 배열 크기, 특징 순서와 로컬 전처리 결과의 일치를 확인합니다.\n'
         '3. 결과 JSON을 내려받습니다. 입력 파일은 세션 종료 시 사라질 수 있습니다.\n\n'
         '데이터를 공개 공유하지 마세요. 국외 전송은 제공기관과 별도 합의한 범위에서만 진행합니다.\n'
         '학습 체크포인트의 주기적 다운로드·재업로드는 C3 학습 노트북에서 처리합니다.\n')
    bootstrap = ('from pathlib import Path\nimport sys, json, gc\n'
                 "if not Path('/content').is_dir():\n    raise RuntimeError('Colab 관리형 런타임에서 실행하세요.')\n"
                 "CODE = Path('/content/fraud-c2-runtime')\nCODE.mkdir(exist_ok=True)\n")
    for name, source in sources.items():
        bootstrap += f"(CODE/{name!r}).write_text({source!r}, encoding='utf-8')\n"
    bootstrap += ("sys.path.insert(0, str(CODE))\n"
                  "from colab_data_bundle import extract_verified, write_json\n"
                  f'EXPECTED = {expected!r}\n'
                  "print('검증 도구 준비 완료. Drive·유료 API는 연결하지 않습니다.')\n")
    cell('code',bootstrap)
    cell('code', "from google.colab import files\nimport os\n"
         "UPLOAD = Path('/content/fraud-c2-upload')\nUPLOAD.mkdir(exist_ok=True)\nos.chdir(UPLOAD)\n"
         "uploaded = files.upload()\n"
         "selected = list(uploaded)\ndel uploaded\ngc.collect()\n"
         "if len(selected) != 1 or selected[0] not in EXPECTED:\n"
         "    raise ValueError('목록에 있는 ZIP 한 개만 선택하세요.')\n"
         "archive = UPLOAD/selected[0]\n"
         "print('업로드:', archive.name, archive.stat().st_size, 'bytes')\n")
    cell('code', "from datetime import datetime, timezone\nimport numpy as np, platform\n"
         "destination = Path('/content/fraud-c2-data')/archive.stem\n"
         "report = extract_verified(archive, destination, EXPECTED[archive.name])\n"
         "report.update(recorded_at_utc=datetime.now(timezone.utc).isoformat(),\n"
         "              python=platform.python_version(), numpy=np.__version__,\n"
         "              archive_sha256=EXPECTED[archive.name], paid_services_used=False)\n"
         "print(json.dumps(report, ensure_ascii=False, indent=2))\n"
         "report_path = UPLOAD/(archive.stem+'-colab-validation.json')\n"
         "write_json(report_path, report)\n")
    cell('code', "files.download(str(report_path))\n")
    notebook = {'cells':cells, 'metadata':{'colab':{'provenance':[]},
                'kernelspec':{'display_name':'Python 3','name':'python3'},
                'language_info':{'name':'python'}}, 'nbformat':4,'nbformat_minor':5}
    Path(destination).write_text(json.dumps(notebook,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    return {'notebook':str(destination), 'source_sha256':{name:hashlib.sha256(source.encode()).hexdigest()
             for name,source in sources.items()}, 'bundles':len(expected)}


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--index', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(build(args.index,args.output)))
