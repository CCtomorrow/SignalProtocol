package com.signalprotocol.l4;

/**
 * 服务端 RPC 请求处理回调接口。
 */
@FunctionalInterface
public interface RpcHandler {

    /**
     * 处理来自对端的 RPC 请求。
     *
     * @param cmdId   指令字
     * @param reqBody 请求载荷
     * @return 处理结果（包含状态码与响应字节数组）
     */
    Result handle(int cmdId, byte[] reqBody) throws Exception;

    record Result(int status, byte[] body) {
        public static Result ok(byte[] body) {
            return new Result(L4Status.OK, body);
        }

        public static Result error(int status, byte[] body) {
            return new Result(status, body);
        }
    }
}
