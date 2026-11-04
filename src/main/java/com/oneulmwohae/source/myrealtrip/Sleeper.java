package com.oneulmwohae.source.myrealtrip;

import java.time.Duration;

/** 호출 간격 대기. 테스트에서 실제로 기다리지 않도록 분리. */
@FunctionalInterface
public interface Sleeper {

    void sleep(Duration duration) throws InterruptedException;

    Sleeper REAL = d -> Thread.sleep(d.toMillis());
}
