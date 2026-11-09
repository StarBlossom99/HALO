package com.safeshift.server.auth;

/**
 * 새 비밀번호 규칙(2026-11-09 결정): 8자 이상, 영문과 숫자를 각각 1개 이상. 폰도 같은 규칙으로 먼저 검사하지만
 * 최종 판단은 서버가 한다. bcrypt는 72바이트까지만 보므로 길이 상한을 둔다.
 */
final class PasswordPolicy {

    static final int MIN_LENGTH = 8;
    static final int MAX_LENGTH = 64;

    private PasswordPolicy() {
    }

    /** 규칙을 어기면 사용자에게 보여 줄 이유를, 지키면 null을 돌려준다. */
    static String violation(String password) {
        if (password.length() < MIN_LENGTH) {
            return "비밀번호는 " + MIN_LENGTH + "자 이상이어야 합니다";
        }
        if (password.length() > MAX_LENGTH) {
            return "비밀번호는 " + MAX_LENGTH + "자 이하여야 합니다";
        }
        boolean hasLetter = password.chars().anyMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'));
        boolean hasDigit = password.chars().anyMatch(c -> c >= '0' && c <= '9');
        if (!hasLetter || !hasDigit) {
            return "비밀번호에 영문과 숫자를 모두 넣어 주세요";
        }
        return null;
    }
}
