#!/usr/bin/env python3
"""写链路并发压测：start -> saveAnswer -> 并发重复 submit -> 轮询出分延迟。

用法：
  python scripts/bench_submit.py --base http://127.0.0.1:8081 --exam-id 1 \
      --teacher t001 --teacher-password teacher123 --students 20 --dup-submit 3

特点：
- 零第三方依赖，仅用 Python 标准库。
- 为本次压测动态创建一批独立学生账号（前缀 bench_u_<ts>_），避免污染演示账号。
- 实测四个关键指标：
  1. 并发 start 延迟（p50 / p95 / p99）
  2. 并发 saveAnswer 延迟（p50 / p95 / p99）
  3. 同一答卷并发重复 submit 的幂等性与延迟（全部应 200，无 500）
  4. 交卷到出分（status == graded）的端到端异步延迟（avg / p50 / p99）
"""
import argparse
import concurrent.futures
import json
import statistics
import time
import urllib.error
import urllib.request


def request_json(base, method, path, token=None, payload=None, timeout=30):
    t0 = time.perf_counter()
    headers = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None
    if payload is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            cost_ms = (time.perf_counter() - t0) * 1000.0
            return resp.status, json.loads(raw) if raw else {}, cost_ms
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        cost_ms = (time.perf_counter() - t0) * 1000.0
        try:
            body = json.loads(raw)
        except Exception:
            body = {"raw": raw}
        return e.code, body, cost_ms


def pct(values, p):
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = min(len(ordered) - 1, max(0, int(round((p / 100.0) * (len(ordered) - 1)))))
    return ordered[idx]


def summary(label, latencies, ok_count, total):
    if not latencies:
        print(f"  {label:<16} 0/{total}")
        return
    print(
        f"  {label:<16} {ok_count}/{total} OK | "
        f"avg {statistics.mean(latencies):.1f}ms | "
        f"p50 {pct(latencies, 50):.1f}ms | "
        f"p95 {pct(latencies, 95):.1f}ms | "
        f"p99 {pct(latencies, 99):.1f}ms"
    )


def main():
    parser = argparse.ArgumentParser(description="online-exam 写链路并发压测")
    parser.add_argument("--base", default="http://127.0.0.1:8081")
    parser.add_argument("--exam-id", type=int, required=True)
    parser.add_argument("--teacher", default="t001")
    parser.add_argument("--teacher-password", default="teacher123")
    parser.add_argument("--students", type=int, default=20)
    parser.add_argument("--dup-submit", type=int, default=3, help="每个学生同时发几次 submit 测幂等")
    parser.add_argument("--poll-timeout", type=float, default=20.0)
    args = parser.parse_args()

    base = args.base.rstrip("/")
    status, body, _ = request_json(
        base, "POST", "/api/auth/login",
        payload={"username": args.teacher, "password": args.teacher_password},
    )
    if status != 200 or body.get("code") != 0:
        raise SystemExit(f"老师登录失败: status={status} body={body}")
    teacher_token = body["data"]["token"]

    prefix = f"bench_{int(time.time())}"
    students = []
    for i in range(args.students):
        uname = f"{prefix}_{i:03d}"
        pwd = f"pw_{prefix}_{i:03d}"
        st, bd, _ = request_json(
            base, "POST", "/api/teacher/users", token=teacher_token,
            payload={"username": uname, "password": pwd, "realName": f"压测{i}", "role": "student"},
        )
        if st != 200 or bd.get("code") != 0:
            raise SystemExit(f"创建压测学生失败: {uname} status={st} body={bd}")
        st2, bd2, _ = request_json(
            base, "POST", "/api/auth/login",
            payload={"username": uname, "password": pwd},
        )
        if st2 != 200 or bd2.get("code") != 0:
            raise SystemExit(f"压测学生登录失败: {uname} status={st2} body={bd2}")
        students.append((uname, bd2["data"]["token"]))

    print(f"准备完成：{len(students)} 个临时学生，目标考试 #{args.exam_id}")

    # 1. 并发 start
    start_lats, sessions = [], []
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(students)) as ex:
        futs = [
            ex.submit(request_json, base, "POST", f"/api/exams/{args.exam_id}/start", tok, {})
            for _, tok in students
        ]
        for (uname, tok), fut in zip(students, futs):
            st, bd, ms = fut.result()
            start_lats.append(ms)
            if st == 200 and bd.get("code") == 0:
                data = bd["data"]
                qids = [q["id"] for q in data.get("paper") or []]
                sessions.append((uname, tok, data["recordId"], qids))
    summary("start", start_lats, len(sessions), len(students))

    # 2. 并发 saveAnswer（每人保存第 1 题）
    save_lats, save_ok = [], 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, len(sessions))) as ex:
        futs = [
            ex.submit(
                request_json, base, "POST", f"/api/records/{rid}/answers", tok,
                {"questionId": qids[0], "answer": "A"},
            )
            for _, tok, rid, qids in sessions if qids
        ]
        for fut in futs:
            st, bd, ms = fut.result()
            save_lats.append(ms)
            if st == 200 and bd.get("code") == 0:
                save_ok += 1
    summary("saveAnswer", save_lats, save_ok, len(save_lats))

    # 3. 并发重复 submit（测幂等）
    submit_lats, submit_ok, submit_5xx = [], 0, 0
    submit_started = {}
    tasks = []
    for uname, tok, rid, _ in sessions:
        submit_started[rid] = time.perf_counter()
        for _ in range(max(1, args.dup_submit)):
            tasks.append((tok, rid))
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, len(tasks))) as ex:
        futs = [
            ex.submit(request_json, base, "POST", f"/api/records/{rid}/submit", tok, {})
            for tok, rid in tasks
        ]
        for fut in futs:
            st, bd, ms = fut.result()
            submit_lats.append(ms)
            if st >= 500:
                submit_5xx += 1
            if st == 200 and bd.get("code") == 0:
                submit_ok += 1
    summary(f"submit x{args.dup_submit}", submit_lats, submit_ok, len(tasks))
    if submit_5xx:
        print(f"  [警告] submit 出现 {submit_5xx} 次 5xx！")

    # 4. 轮询出分延迟
    grade_lats, graded_scores = [], set()

    def wait_graded(item):
        _, tok, rid, _ = item
        deadline = time.perf_counter() + args.poll_timeout
        while time.perf_counter() < deadline:
            st, bd, _ = request_json(base, "GET", f"/api/records/{rid}/result", token=tok, timeout=10)
            if st == 200 and bd.get("code") == 0:
                return (time.perf_counter() - submit_started[rid]) * 1000.0, bd["data"].get("score")
            time.sleep(0.02)
        return None, None

    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, len(sessions))) as ex:
        for lat, score in ex.map(wait_graded, sessions):
            if lat is not None:
                grade_lats.append(lat)
                graded_scores.add(score)
    summary("graded(e2e)", grade_lats, len(grade_lats), len(sessions))
    print(f"  出分集合（同一答法应一致）: {sorted(graded_scores, key=lambda x: -1 if x is None else x)}")


if __name__ == "__main__":
    main()
