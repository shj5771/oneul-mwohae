"""리허설 부하: 로드밸런서로 피드 API 를 계속 부르고 요청마다 (시각, 결과)를 CSV 로 남긴다.

    python3 load.py <결과.csv> <멈춤 파일>   멈춤 파일이 생기면 끝낸다
"""
import csv
import os
import sys
import threading
import time
import urllib.error
import urllib.request

URL = "http://localhost:8088/api/deals"
THREADS = 8

out_path, stop_path = sys.argv[1], sys.argv[2]
rows, lock = [], threading.Lock()


def worker():
    while not os.path.exists(stop_path):
        start = time.time()
        try:
            with urllib.request.urlopen(URL, timeout=5) as r:
                result = str(r.status)
        except urllib.error.HTTPError as e:
            result = str(e.code)
        except Exception as e:  # 연결 거부·시간 초과
            result = type(e).__name__
        with lock:
            rows.append((round(start, 3), result, round((time.time() - start) * 1000, 1)))
        time.sleep(0.02)


threads = [threading.Thread(target=worker) for _ in range(THREADS)]
for t in threads:
    t.start()
for t in threads:
    t.join()
with open(out_path, "w", newline="") as f:
    w = csv.writer(f)
    w.writerow(["t", "result", "ms"])
    w.writerows(sorted(rows))
