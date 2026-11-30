/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.runtime;

import com.openjiuwen.swarm.gateway.GatewayServer;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelManager;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelayBroker;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.SshKeyIssuer;

/** Runtime services deliberately exposed to trusted gateway extensions. */
public record GatewayRuntime(ChannelManager channelManager, GatewayServer gatewayServer,
        SshRelayBroker sshRelayBroker, SshKeyIssuer sshKeyIssuer) {
}
