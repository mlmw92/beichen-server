package com.inspur.beichen.container;

/**
 * 一条可直连的 Docker 端点；{@code addr} 只在 Server 内部流转，不进入任何响应体。
 *
 * @param node      所属节点
 * @param name      端点名称
 * @param addr      daemon 地址（tcp/http/unix）
 * @param reachable 是否标记为可达
 */
public record DockerEndpoint(String node, String name, String addr, boolean reachable) {
}
