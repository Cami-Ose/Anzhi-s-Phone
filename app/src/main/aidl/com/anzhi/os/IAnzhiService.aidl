// IAnzhiService.aidl — 安知手机 系统级 Binder 接口

package com.anzhi.os;

interface IAnzhiService {
    /** 获取会话历史。 */
    String getSessionHistory(String sessionId);

    /** 结束并清理一个会话。 */
    void endSession(String sessionId);

    /** 列出当前调用方的所有会话。 */
    String listSessions(int limit);
}
