package com.yorijori.common.exception;

public enum CommonErrorCode implements ErrorCode {

    VALIDATION_ERROR(400, "VALIDATION_ERROR", "입력값이 올바르지 않습니다."),
    UNAUTHORIZED(401, "UNAUTHORIZED", "인증이 필요합니다."),
    FORBIDDEN(403, "FORBIDDEN", "접근 권한이 없습니다."),
    /** 주소가 틀린 경우. 대상이 없으면 각 서비스의 *_NOT_FOUND를 쓴다. */
    ENDPOINT_NOT_FOUND(404, "ENDPOINT_NOT_FOUND", "요청한 주소를 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(405, "METHOD_NOT_ALLOWED", "지원하지 않는 HTTP 메서드입니다."),
    /** 같은 멱등 키의 요청을 아직 처리 중인 경우 */
    COMMAND_IN_PROGRESS(409, "COMMAND_IN_PROGRESS", "같은 요청을 처리하고 있습니다."),
    VERSION_CONFLICT(409, "VERSION_CONFLICT", "다른 곳에서 먼저 수정되었습니다."),
    UNSUPPORTED_MEDIA_TYPE(415, "UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 데이터 형식입니다."),
    /** 같은 멱등 키로 다른 내용을 보낸 경우 */
    COMMAND_PAYLOAD_MISMATCH(422, "COMMAND_PAYLOAD_MISMATCH", "같은 요청 키로 다른 내용을 보낼 수 없습니다."),
    /** 수정 요청에 버전 헤더가 없는 경우 */
    PRECONDITION_REQUIRED(428, "PRECONDITION_REQUIRED", "버전 정보가 필요합니다."),
    INTERNAL_ERROR(500, "INTERNAL_ERROR", "서버 내부 오류가 발생했습니다."),
    SERVICE_UNAVAILABLE(503, "SERVICE_UNAVAILABLE", "서비스에 연결할 수 없습니다."),

    // 아래는 각 서비스가 새 이름으로 옮긴 뒤 삭제한다

    /** @deprecated {@link #VALIDATION_ERROR}를 쓴다. */
    @Deprecated
    INVALID_INPUT(400, "COMMON_400", "잘못된 요청입니다."),
    /** @deprecated 주소가 틀리면 {@link #ENDPOINT_NOT_FOUND}, 대상이 없으면 각 서비스의 *_NOT_FOUND를 쓴다. */
    @Deprecated
    NOT_FOUND(404, "COMMON_404", "요청한 리소스를 찾을 수 없습니다."),
    /** @deprecated {@link #COMMAND_IN_PROGRESS}, {@link #VERSION_CONFLICT} 또는 각 서비스의 코드를 쓴다. */
    @Deprecated
    CONFLICT(409, "COMMON_409", "리소스 상태가 충돌했습니다."),
    /** @deprecated {@link #INTERNAL_ERROR}를 쓴다. */
    @Deprecated
    INTERNAL_SERVER_ERROR(500, "COMMON_500", "서버 내부 오류가 발생했습니다.");

    private final int status;
    private final String code;
    private final String message;

    CommonErrorCode(int status, String code, String message) {
        this.status = status;
        this.code = code;
        this.message = message;
    }

    @Override
    public int status() {
        return status;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }
}
