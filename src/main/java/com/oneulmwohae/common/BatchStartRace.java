package com.oneulmwohae.common;

/**
 * 같은 Job·같은 날짜를 여러 서버가 같은 순간에 시작했을 때, "다른 서버가 먼저 시작해서 내가 졌다"는 뜻의 예외인지 가린다.
 * 진 쪽은 오류가 아니라 거절로 다룬다(그 날짜는 이긴 쪽이 돌린다).
 *
 * <p>Spring Batch 6 에서 진 쪽이 받는 예외는 두 가지다.
 * <ol>
 *   <li>직렬화 실패(SQLSTATE 40001) — 실행 기록을 만드는 트랜잭션(SERIALIZABLE) 둘이 겹쳤을 때</li>
 *   <li>"Cannot find any job execution for job instance" — Batch 6 은 JobInstance 와 JobExecution 을 트랜잭션 두 개로
 *       나눠 만든다. 다른 서버가 JobInstance 만 만들고 JobExecution 을 아직 못 만든 틈에 시작하면, 실행 없는 인스턴스를 보고
 *       IllegalStateException 을 던진다. 두 대 동시 시작 테스트(20회)에서는 안 나왔고, 인스턴스 4개를 같은 초에 깨운
 *       리허설(deploy/local-ha)에서 한 번 나왔다 (2026-12-08)</li>
 * </ol>
 */
public final class BatchStartRace {

    private static final String INSTANCE_WITHOUT_EXECUTION = "Cannot find any job execution for job instance";

    private BatchStartRace() {
    }

    public static boolean lostToAnotherInstance(Throwable e) {
        if (SqlStates.isSerializationFailure(e)) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof IllegalStateException && t.getMessage() != null
                    && t.getMessage().startsWith(INSTANCE_WITHOUT_EXECUTION)) {
                return true;
            }
        }
        return false;
    }
}
