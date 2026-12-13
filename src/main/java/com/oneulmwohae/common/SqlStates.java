package com.oneulmwohae.common;

import java.sql.SQLException;

/** PostgreSQL 오류 코드(SQLSTATE) 판별. */
public final class SqlStates {

    /** 직렬화 실패. SERIALIZABLE 트랜잭션 두 개가 겹쳐 하나가 진 경우 */
    public static final String SERIALIZATION_FAILURE = "40001";

    private SqlStates() {
    }

    /**
     * 배치 실행 기록을 만드는 트랜잭션(SERIALIZABLE)에서 이 오류가 나면 "다른 인스턴스가 같은 순간에 같은 Job 을 시작했다"는 뜻이다.
     * 예외가 여러 겹으로 감싸여 오므로 원인 사슬을 따라가며 찾는다.
     */
    public static boolean isSerializationFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql && SERIALIZATION_FAILURE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
