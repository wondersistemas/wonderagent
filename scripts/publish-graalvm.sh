#!/usr/bin/env bash
# Publica a GraalVM Community (Windows x64 .zip + Linux x64 .tar.gz) no Reposilite como
#   br.com.wonder.jdk:graalvm-community:<versão>  (classifiers windows-x64 / linux-x64)
# para ser provisionada pelo WonderAgent como JDK do WildFly.
#
# Uso:
#   scripts/publish-graalvm.sh <versão> [--tag <tag-github>] [--repo-url <url>] [--repository-id <id>] [--dry-run]
#
# Exemplos:
#   scripts/publish-graalvm.sh 25.0.2                                  # tag jdk-25.0.2
#   scripts/publish-graalvm.sh 25.0.5.1 --tag graal-25.6.5.1           # releases "Innovation"
#
# Credenciais: <server> com o mesmo id de --repository-id (padrão wonder-reposilite) no ~/.m2/settings.xml.
# Ver docs/operations/publishing-jdk.md.
set -euo pipefail

GH_REPO="graalvm/graalvm-ce-builds"
GROUP_ID="br.com.wonder.jdk"
ARTIFACT_ID="graalvm-community"
REPO_URL="http://192.168.0.86:8082/wnfe-releases"
REPOSITORY_ID="wonder-reposilite"
TAG=""
DRY_RUN=false

usage() { sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }

[[ $# -ge 1 ]] || usage
VERSION="$1"; shift
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag) TAG="$2"; shift 2 ;;
    --repo-url) REPO_URL="$2"; shift 2 ;;
    --repository-id) REPOSITORY_ID="$2"; shift 2 ;;
    --dry-run) DRY_RUN=true; shift ;;
    -h|--help) usage ;;
    *) echo "Opção desconhecida: $1" >&2; usage ;;
  esac
done
[[ "$VERSION" =~ ^[0-9][0-9A-Za-z.+_-]*$ ]] || { echo "Versão inválida: $VERSION" >&2; exit 1; }
TAG="${TAG:-jdk-$VERSION}"

for bin in curl jq sha256sum mvn; do
  command -v "$bin" >/dev/null || { echo "Dependência ausente: $bin" >&2; exit 1; }
done

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "==> Consultando release $TAG em $GH_REPO"
RELEASE_JSON="$WORK/release.json"
curl -fsSL -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/$GH_REPO/releases/tags/$TAG" -o "$RELEASE_JSON" \
  || { echo "Release '$TAG' não encontrada — use --tag" >&2; exit 1; }

asset_url() {  # $1 = sufixo do asset (ex: _linux-x64_bin.tar.gz)
  jq -r --arg s "$1" '.assets[] | select(.name | startswith("graalvm-community-jdk-") and endswith($s)) | .browser_download_url' \
    "$RELEASE_JSON" | head -n1
}

download_verified() {  # $1 = sufixo, $2 = arquivo de saída
  local url; url="$(asset_url "$1")"
  [[ -n "$url" ]] || { echo "Asset *$1 ausente na release $TAG" >&2; exit 1; }
  echo "==> Baixando $(basename "$url")"
  curl -fL --retry 3 -o "$2" "$url"
  curl -fsSL -o "$2.sha256" "$url.sha256"
  local expected actual
  expected="$(awk '{print tolower($1)}' "$2.sha256")"
  actual="$(sha256sum "$2" | awk '{print $1}')"
  if [[ "$expected" != "$actual" ]]; then
    echo "SHA-256 divergente para $(basename "$url"): esperado $expected, obtido $actual" >&2
    exit 1
  fi
  echo "    SHA-256 OK ($actual)"
}

LINUX_FILE="$WORK/$ARTIFACT_ID-$VERSION-linux-x64.tar.gz"
WINDOWS_FILE="$WORK/$ARTIFACT_ID-$VERSION-windows-x64.zip"
download_verified "_linux-x64_bin.tar.gz" "$LINUX_FILE"
download_verified "_windows-x64_bin.zip" "$WINDOWS_FILE"

echo "==> Publicando $GROUP_ID:$ARTIFACT_ID:$VERSION em $REPO_URL ($REPOSITORY_ID)"
# POM mínimo como artefato principal; os pacotes vão como anexos com classifier,
# preservando a extensão (.tar.gz / .zip). O deploy gera .sha1/.md5 de cada arquivo —
# o agente valida o download por esse .sha1.
MVN_CMD=(mvn -B -N org.apache.maven.plugins:maven-deploy-plugin:3.1.2:deploy-file
  -Durl="$REPO_URL" -DrepositoryId="$REPOSITORY_ID"
  -DgroupId="$GROUP_ID" -DartifactId="$ARTIFACT_ID" -Dversion="$VERSION"
  -Dpackaging=pom
  -Dfile="$WORK/pom.xml"
  -Dfiles="$LINUX_FILE,$WINDOWS_FILE" -Dclassifiers=linux-x64,windows-x64 -Dtypes=tar.gz,zip)

cat > "$WORK/pom.xml" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$GROUP_ID</groupId>
  <artifactId>$ARTIFACT_ID</artifactId>
  <version>$VERSION</version>
  <packaging>pom</packaging>
  <name>GraalVM Community JDK $VERSION (redistribuição para o WonderAgent)</name>
  <description>Origem: https://github.com/$GH_REPO/releases/tag/$TAG</description>
  <licenses>
    <license><name>GPLv2 with Classpath Exception</name></license>
  </licenses>
</project>
EOF

if $DRY_RUN; then
  printf '==> --dry-run: comando não executado:\n   '; printf '%q ' "${MVN_CMD[@]}"; echo
  exit 0
fi
(cd "$WORK" && "${MVN_CMD[@]}")

echo "==> Conferindo publicação"
BASE="$REPO_URL/${GROUP_ID//.//}/$ARTIFACT_ID/$VERSION"
for f in "$ARTIFACT_ID-$VERSION-linux-x64.tar.gz" "$ARTIFACT_ID-$VERSION-windows-x64.zip"; do
  code="$(curl -s -o /dev/null -w '%{http_code}' -I "$BASE/$f.sha1")"
  echo "    $f.sha1 → HTTP $code"
done
echo "OK — configure jdkVersion=$VERSION no servidor central ou JDK_PROVISIONING_VERSION=$VERSION no .env do agente."
