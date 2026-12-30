package com.yorijori.preference.dto;

/** 명령을 처리한 직후 다음 조합에 쓰는 기본 인원. */
public record HouseholdSize(int householdSize) {

    /**
     * @param headcount 저장할 기본 인원. null이면 저장값을 지우고 온보딩 기준으로 돌아간다
     */
    public record Command(Integer headcount) {}

    /** @param version 이 명령을 처리한 직후의 프로필 판. 재전송에도 같은 값을 돌려준다 */
    public record Applied(int householdSize, long version) {}
}
