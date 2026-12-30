/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.shenyu.e2e.testcase.tars;

import com.qq.tars.net.core.nio.SelectorManager;
import com.qq.tars.protocol.annotation.Servant;
import com.qq.tars.rpc.protocol.ServantProtocolFactory;
import com.qq.tars.rpc.protocol.tars.TarsCodec;
import com.qq.tars.rpc.protocol.tars.support.AnalystManager;
import com.qq.tars.server.apps.XmlAppContext;
import com.qq.tars.server.config.ConfigurationManager;
import com.qq.tars.server.config.ServantAdapterConfig;
import com.qq.tars.server.config.ServerConfig;
import com.qq.tars.server.core.AppContext;
import com.qq.tars.server.core.AppContextManager;
import com.qq.tars.server.core.ServantHomeSkeleton;
import com.qq.tars.server.core.TarsServantProcessor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serves two TARS objects on one loopback endpoint so a metadata change is visible in the reply.
 */
final class TarsProvider extends XmlAppContext implements AutoCloseable {

    static final String FIRST = "Shenyu.Test.FirstObj";

    static final String SECOND = "Shenyu.Test.SecondObj";

    private final ServerConfig previousConfig = ConfigurationManager.getInstance().getServerConfig();

    private final AppContext previousContext = AppContextManager.getInstance().getAppContext();

    private final Map<String, ServantHomeSkeleton> servants = new LinkedHashMap<>();

    private final ServerSocketChannel socket;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final SelectorManager selectors = new SelectorManager(1, new ServantProtocolFactory(new TarsCodec("UTF-8")),
            executor, new TarsServantProcessor(), true, "tars-e2e", false);

    private volatile String lastRequest;

    TarsProvider() throws IOException {
        socket = ServerSocketChannel.open();
    }

    int start() throws IOException {
        ServerConfig config = new ServerConfig().setServantAdapterConfMap(new LinkedHashMap<>());
        for (String name : List.of(FIRST, SECOND)) {
            EchoService service = value -> echo(name, value);
            servants.put(name, new ServantHomeSkeleton(name, service, EchoService.class, null, null, -1));
            AnalystManager.getInstance().registry("", EchoService.class, name);
            config.getServantAdapterConfMap().put(name, new ServantAdapterConfig().setServant(name));
        }
        ConfigurationManager.getInstance().setServerConfig(config);
        AppContextManager.getInstance().setAppContext(this);
        // Bind once and give the live channel to TARS so no other process can claim the port.
        socket.bind(new InetSocketAddress("127.0.0.1", 0));
        socket.configureBlocking(false);
        selectors.start();
        selectors.getReactor(0).registerChannel(socket, SelectionKey.OP_ACCEPT);
        return socket.socket().getLocalPort();
    }

    private String echo(final String name, final String value) {
        lastRequest = value;
        return switch (value) {
            case "fail" -> throw new IllegalArgumentException("Rejected by TARS provider");
            case "missing" -> null;
            case "empty" -> "";
            default -> name + "/" + value;
        };
    }

    @Override
    public ServantHomeSkeleton getCapHomeSkeleton(final String name) {
        return servants.get(name);
    }

    String lastRequest() {
        return lastRequest;
    }

    @Override
    public void close() throws IOException {
        try {
            socket.close();
            selectors.stop();
        } finally {
            executor.shutdownNow();
            AppContextManager.getInstance().setAppContext(previousContext);
            ConfigurationManager.getInstance().setServerConfig(previousConfig);
        }
    }

    @Servant
    public interface EchoService {

        String echo(String value);
    }
}
