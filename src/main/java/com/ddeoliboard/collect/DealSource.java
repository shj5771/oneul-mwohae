package com.ddeoliboard.collect;

import java.util.List;

import com.ddeoliboard.listing.SourceType;

/**
 * 소스 어댑터. 소스 하나당 구현체 하나.
 * fetch 는 네트워크 호출이므로 트랜잭션 밖에서 불린다.
 */
public interface DealSource {

    SourceType type();

    /** 현재 판매 중인 상품 전체를 가져온다. 실패하면 예외를 던진다 (부분 결과를 돌려주지 않는다). */
    List<CollectedListing> fetch() throws Exception;
}
