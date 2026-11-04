package com.oneulmwohae.source.myrealtrip;

/** MCP 호출 오류. 메시지에 API 키를 넣지 않는다. */
public class McpException extends RuntimeException {

    public McpException(String message) {
        super(message);
    }
}
