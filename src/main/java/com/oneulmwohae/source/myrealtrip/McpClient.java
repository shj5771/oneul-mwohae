package com.oneulmwohae.source.myrealtrip;

import java.util.Map;

/** MCP 도구 하나를 호출해 결과 텍스트를 돌려준다. 테스트에서 가짜로 바꿔 끼우기 위한 경계. */
public interface McpClient {

    /**
     * @throws RateLimitedException 호출 제한에 걸렸을 때
     * @throws McpException 그 밖의 오류
     */
    String callTool(String name, Map<String, Object> arguments);
}
