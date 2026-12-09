package com.signalprotocol.l2;

/**
 * 协议会话状态机状态。
 */
public enum SessionState {
    CLOSED,
    SYN_SENT,
    ESTABLISHED,
    CLOSED_ERROR
}
