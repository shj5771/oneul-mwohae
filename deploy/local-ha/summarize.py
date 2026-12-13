"""리허설 결과 요약: 구간(phases.txt)별 요청 수·실패 수, 실패가 이어진 시간.

    python3 summarize.py <요청.csv> <phases.txt>
phases.txt 는 "유닉스시각 구간이름" 줄들. 다음 줄의 시각까지가 그 구간이다.
"""
import csv
import sys

req_path, phase_path = sys.argv[1], sys.argv[2]
with open(req_path) as f:
    rows = [(float(r["t"]), r["result"]) for r in csv.DictReader(f)]
phases = []
with open(phase_path) as f:
    for line in f:
        t, name = line.strip().split(" ", 1)
        phases.append((float(t), name))
phases.append((float("inf"), "끝"))

print(f"{'구간':<34} {'요청':>6} {'실패':>5}  실패 종류 / 실패가 이어진 시간")
for (start, name), (end, _) in zip(phases, phases[1:]):
    part = [r for r in rows if start <= r[0] < end]
    fails = [r for r in part if r[1] != "200"]
    kinds = {}
    for _, k in fails:
        kinds[k] = kinds.get(k, 0) + 1
    span = f"{fails[-1][0] - fails[0][0]:.1f}초 ({min(f[0] for f in fails) - start:.1f}초 뒤부터)" if fails else "-"
    print(f"{name:<34} {len(part):>6} {len(fails):>5}  {kinds or ''} {span}")
total_fail = sum(1 for r in rows if r[1] != "200")
print(f"{'전체':<34} {len(rows):>6} {total_fail:>5}")
