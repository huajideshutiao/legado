#!/usr/bin/env bash
# 校验 jpackage 最终 app-image (安装器与便携包的共同输入): 必须含 QuickJS 库, 且每个 jar 都不带签名文件——
# 产物里的 jar 全被 ProGuard 重写过, 残留 META-INF/*.SF 会让 JVM 逐条校验被改写的 class 摘要, 加载即抛 SecurityException (2026-11-02 beta 桌面三端启动必崩)
# 用法: verify-app-image.sh <app-image 目录> <QuickJS 库文件名>
set -eo pipefail

app_images="$1"
lib="$2"
test -d "$app_images"
matches=()
while IFS= read -r -d '' file; do matches+=("$file"); done < <(find "$app_images" -type f -name "$lib" -print0)
if [ "${#matches[@]}" -eq 0 ]; then
  echo "::error::QuickJS library $lib is missing from final app image tree: $app_images"
  exit 1
fi
printf 'Verified packaged QuickJS library: %s\n' "${matches[@]}"

# 判定口径与 JVM 一致 (SignatureFileVerifier.isSigningRelated): META-INF 直接子层、扩展名 SF/DSA/RSA/EC、大小写不敏感
jars=0
signed=()
while IFS= read -r -d '' jar; do
  jars=$((jars + 1))
  if ! listing=$(jar tf "$jar" 2>&1); then
    printf '::error::cannot read jar entries: %s\n%s\n' "$jar" "$listing"
    exit 1
  fi
  hits=$(printf '%s\n' "$listing" | tr -d '\r' | grep -iE '^META-INF/[^/]+\.(SF|DSA|RSA|EC)$' || true)
  if [ -n "$hits" ]; then
    signed+=("$jar: $(echo "$hits" | tr '\n' ' ')")
  fi
done < <(find "$app_images" -type f -name '*.jar' -print0)
if [ "$jars" -eq 0 ]; then
  echo "::error::no jar found under final app image tree: $app_images"
  exit 1
fi
if [ "${#signed[@]}" -ne 0 ]; then
  printf '::error::%s\n' "jar in final app image still carries signature files (JVM will verify rewritten classes and throw SecurityException):" "${signed[@]}"
  exit 1
fi
printf 'Verified %d packaged jars carry no signature files\n' "$jars"
