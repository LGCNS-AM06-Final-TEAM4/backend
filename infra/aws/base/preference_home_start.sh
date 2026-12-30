# preference-service 시작 스크립트 (preference_home.tf). 속성 사전을 S3에서 받는 일은 뒤에서 돌고, java는 기다리지 않고 켠다.
# 받지 못해도 찜과 온보딩은 돈다. 앱은 1분마다 파일을 다시 찾으므로 늦게 받아도 다시 켤 필요가 없다.
# 임시 자격 증명은 표준 입력으로만 curl에 넘긴다. 환경변수, 프로세스 목록, 로그에 남기지 않는다.
fetch() {
  file=$PREFERENCE_SNAPSHOT_DICTIONARY_FILE
  umask 077
  mkdir -p "$(dirname "$file")" || { reason="폴더를 만들지 못함"; return 1; }
  cred=$(curl -fs --max-time 5 "http://169.254.170.2$AWS_CONTAINER_CREDENTIALS_RELATIVE_URI" | tr -d '\n') || cred=
  field() { printf '%s' "$cred" | sed -n "s/.*\"$1\" *: *\"\([^\"]*\)\".*/\1/p"; }
  id=$(field AccessKeyId) secret=$(field SecretAccessKey) token=$(field Token) cred=
  [ -n "$id" ] && [ -n "$secret" ] && [ -n "$token" ] || { reason="태스크 역할의 자격 증명을 받지 못함"; return 1; }
  # 오류 문구에는 버킷 이름(계정 번호)이 들어갈 수 있어 HTTP 번호와 curl 종료 코드만 남긴다
  http=$(printf 'user = "%s:%s"\nheader = "x-amz-security-token: %s"\n' "$id" "$secret" "$token" \
    | curl -K - -fs --proto '=https' --connect-timeout 5 --max-time 60 --max-filesize 20971520 \
        --aws-sigv4 "aws:amz:$DICTIONARY_REGION:s3" -o "$file.part" -w '%{http_code}' "$DICTIONARY_URL")
  code=$? id= secret= token=
  [ "$code" = 0 ] || { rm -f "$file.part"; reason="S3 HTTP $http, curl $code"; return 1; }
  echo "$PREFERENCE_SNAPSHOT_DICTIONARY_SHA256  $file.part" | sha256sum -c --status \
    || { rm -f "$file.part"; reason="SHA-256이 다름"; return 1; }
  mv "$file.part" "$file" # 앱이 받다 만 파일을 읽지 않게 이름을 마지막에 바꾼다
}

(
  wait=5
  until fetch; do
    echo "속성 사전을 받지 못했어요 ($reason). ${wait}초 뒤 다시 받아요."
    sleep "$wait"
    wait=60
  done
  echo "속성 사전을 받았어요."
) &

# 아래 줄은 docker/java/Dockerfile의 ENTRYPOINT와 같아야 한다 (다르면 plan이 멈춘다)
exec java ${JAVA_OPTS} -jar /app/app.jar
