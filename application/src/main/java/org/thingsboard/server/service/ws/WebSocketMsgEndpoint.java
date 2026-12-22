// SPDX-FileCopyrightText: Copyright The Thingsboard Authors
// SPDX-License-Identifier: Apache-2.0
package org.thingsboard.server.service.ws;

import org.springframework.web.socket.CloseStatus;
import org.thingsboard.server.service.security.model.SecurityUser;

import java.io.IOException;
import java.util.function.Predicate;

/**
 * Created by ashvayka on 27.03.18.
 */
public interface WebSocketMsgEndpoint {

    void send(WebSocketSessionRef sessionRef, int subscriptionId, String msg) throws IOException;

    void sendPing(WebSocketSessionRef sessionRef, long currentTime) throws IOException;

    void close(WebSocketSessionRef sessionRef, CloseStatus withReason) throws IOException;

    boolean isOpen(String sessionId);

    /** Yahtec : ferme toutes les connexions authentifiees dont l'utilisateur repond au filtre. */
    void closeSessions(Predicate<SecurityUser> filter, CloseStatus reason);
}
