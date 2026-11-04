package com.oneulmwohae.collect;

public enum CollectionStatus {
    /** 정상. 이번에 안 보인 상품은 만료 처리됨 */
    SUCCESS,
    /** 수집량이 평소보다 급감 (파서 깨짐 의심). 받은 건 저장했지만 만료 처리는 건너뜀 */
    SUSPICIOUS,
    /** fetch 자체가 실패. 기존 데이터는 건드리지 않음 */
    FAILED
}
