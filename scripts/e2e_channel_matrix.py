#!/usr/bin/env python3
import os
import subprocess
import tempfile
import time

ADB = "/Users/mac/Library/Android/sdk/platform-tools/adb"
INBOX = os.path.expanduser("~/Library/Application Support/Lainux/inbox")
SERVICES = os.path.expanduser("~/Library/Services")


def run(cmd, timeout=15):
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)


def check_usb_device():
    r = run([ADB, "devices"])
    lines = [l for l in r.stdout.splitlines()[1:] if "\tdevice" in l]
    return lines[0].split("\t")[0] if lines else None


def check_finder_quick_action():
    matches = [f for f in os.listdir(SERVICES) if f.startswith("隔空投送到 ") and f.endswith(".workflow")]
    if not matches:
        return False, "未找到访达快速操作"
    wf = os.path.join(SERVICES, matches[0], "Contents")
    r = run(["plutil", "-lint", os.path.join(wf, "Info.plist"), os.path.join(wf, "document.wflow")])
    return r.returncode == 0, matches[0]


def test_finder_quick_action_delivery():
    os.makedirs(INBOX, exist_ok=True)
    with tempfile.NamedTemporaryFile(prefix="nxlink_qa_", suffix=".txt", delete=True) as tmp:
        tmp.write(b"NXLink 2.3 Finder Quick Action E2E verification\n")
        tmp.flush()
        job = os.path.join(INBOX, f"send_e2e_{int(time.time())}.txt")
        with open(job, "w") as fh:
            fh.write(tmp.name + "\n")
        run(["/usr/bin/notifyutil", "-p", "com.lainux.nxlink.sendFiles"])
        time.sleep(2.5)
        return not os.path.exists(job)


def test_deep_link_intent():
    r = run([ADB, "shell", "cmd", "package", "resolve-activity", "-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE", "-d", "nxlink://pair?k=test"])
    return "com.nxlink.app" in r.stdout


def main():
    serial = check_usb_device()
    print(f"[1] USB ADB 设备: {serial or '未连接'}")
    ok_wf, wf_name = check_finder_quick_action()
    print(f"[2] 访达快速操作: {'OK' if ok_wf else 'FAIL'} ({wf_name})")
    drained = test_finder_quick_action_delivery()
    print(f"[3] 访达快速操作 Darwin 投递消费: {'OK' if drained else 'FAIL'}")
    if serial:
        dl = test_deep_link_intent()
        print(f"[4] Android 系统相机深链 nxlink://pair 解析注册: {'OK' if dl else 'FAIL'}")


if __name__ == "__main__":
    main()
