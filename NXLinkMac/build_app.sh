#!/bin/bash
#
# NXLinkMac 一键打包脚本
#   1) swift build -c release
#   2) 组装最小 .app（Info.plist + MacOS/NXLinkMac + PkgInfo）
#   3) codesign --force --deep --sign -  本地临时（ad-hoc）签名
#   4) 校验签名与 bundle 完整性
#
# 用法:
#   ./build_app.sh            # 只构建并产出 build/NXLinkMac.app
#   ./build_app.sh --run      # 构建完成后直接 open 启动（触发蓝牙授权弹窗）
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

CONFIG="release"
APP_NAME="NXLinkMac"
BUNDLE_ID="com.nxlink.mac"
BUILD_ROOT="$SCRIPT_DIR/build"
APP_BUNDLE="$BUILD_ROOT/$APP_NAME.app"
CONTENTS_DIR="$APP_BUNDLE/Contents"
MACOS_DIR="$CONTENTS_DIR/MacOS"
RESOURCES_DIR="$CONTENTS_DIR/Resources"

RUN_AFTER_BUILD="false"
if [[ "${1:-}" == "--run" ]]; then
    RUN_AFTER_BUILD="true"
fi

step() {
    printf '\n==> %s\n' "$1"
}

fail() {
    printf '\n[FAIL] %s\n' "$1" >&2
    exit 1
}

step "[1/5] swift build -c $CONFIG"
swift build -c "$CONFIG" --product "$APP_NAME"

BIN_PATH="$(swift build -c "$CONFIG" --show-bin-path)/$APP_NAME"
[[ -x "$BIN_PATH" ]] || fail "未找到可执行产物: $BIN_PATH"

step "[2/5] 组装 $APP_NAME.app"
/bin/rm -rf "$APP_BUNDLE"
mkdir -p "$MACOS_DIR" "$RESOURCES_DIR"
cp "$BIN_PATH" "$MACOS_DIR/$APP_NAME"
chmod 755 "$MACOS_DIR/$APP_NAME"

step "[3/5] 写入 Info.plist / PkgInfo"
cp "$SCRIPT_DIR/Info.plist" "$CONTENTS_DIR/Info.plist"
printf 'APPL????' > "$CONTENTS_DIR/PkgInfo"
/usr/bin/plutil -lint "$CONTENTS_DIR/Info.plist" > /dev/null || fail "Info.plist 格式非法"

# 清理可能携带的隔离属性，避免首次启动被 Gatekeeper 拦截。
/usr/bin/xattr -cr "$APP_BUNDLE" 2>/dev/null || true

step "[4/5] codesign（本地临时签名）"
/usr/bin/codesign --force --deep --sign - \
    --identifier "$BUNDLE_ID" \
    --timestamp=none \
    "$APP_BUNDLE" || fail "codesign 失败"

step "[5/5] 校验产物"
/usr/bin/codesign --verify --deep --strict --verbose=2 "$APP_BUNDLE" || fail "签名校验失败"
/usr/bin/plutil -extract CFBundleIdentifier raw "$CONTENTS_DIR/Info.plist" > /dev/null || fail "bundle id 缺失"

printf '\n[OK] 产物: %s\n' "$APP_BUNDLE"
printf '     大小: %s\n' "$(du -sh "$APP_BUNDLE" | awk '{print $1}')"
printf '     架构: %s\n' "$(file -b "$MACOS_DIR/$APP_NAME" | cut -d: -f2 | sed 's/^ //')"
printf '\n首次启动会弹出「蓝牙」授权对话框，必须点「允许」，否则 CBManager 状态会是 .unauthorized。\n'
printf '启动命令: open "%s"\n' "$APP_BUNDLE"
printf '自检命令: "%s/Contents/MacOS/%s" --self-test\n' "$APP_BUNDLE" "$APP_NAME"

if [[ "$RUN_AFTER_BUILD" == "true" ]]; then
    printf '\n==> open "%s"\n' "$APP_BUNDLE"
    open "$APP_BUNDLE"
fi
