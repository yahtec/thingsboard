// SPDX-FileCopyrightText: Copyright The Thingsboard Authors
// SPDX-License-Identifier: Apache-2.0
package org.thingsboard.server.service.ws;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.thingsboard.server.common.data.EntityType;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.audit.ActionType;
import org.thingsboard.server.common.data.id.CustomerId;
import org.thingsboard.server.common.data.relation.EntityRelation;
import org.thingsboard.server.common.data.security.event.UserCredentialsInvalidationEvent;
import org.thingsboard.server.common.data.security.event.UserSessionInvalidationEvent;
import org.thingsboard.server.dao.eventsourcing.RelationActionEvent;
import org.thingsboard.server.dao.eventsourcing.SaveEntityEvent;
import org.thingsboard.server.queue.util.TbCoreComponent;
import org.thingsboard.server.service.security.scope.AccessScopeService;
import org.thingsboard.server.service.security.scope.PortfolioAccess;
import org.thingsboard.server.service.user.cache.UserAuthDetailsCache;

/**
 * Coupe les connexions WebSocket dont les droits viennent d'etre retires ou reduits.
 *
 * <p>Une connexion n'est authentifiee qu'a son ouverture : sans cette coupure, un compte
 * desactive ou un site retire du portefeuille reste visible tant que la page est ouverte.
 * L'interface se reconnecte seule apres 2 s, avec les droits a jour ou un refus.</p>
 *
 * <p>Les evenements sont traites apres la validation de la transaction : une reconnexion
 * immediate relit donc les nouveaux droits.</p>
 */
@Component
@TbCoreComponent
@RequiredArgsConstructor
public class WebSocketSessionRevocationListener {

    /** L'interface se reconnecte sans message d'erreur sur ce code (cf. websocket.service.ts). */
    private static final CloseStatus ACCESS_CHANGED = CloseStatus.SERVICE_RESTARTED.withReason("Access rights changed");

    private final WebSocketMsgEndpoint msgEndpoint;
    private final AccessScopeService accessScopeService;
    private final UserAuthDetailsCache userAuthDetailsCache;

    /** Desactivation, suppression ou changement de mot de passe : toutes les connexions de l'utilisateur. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onCredentialsInvalidated(UserCredentialsInvalidationEvent event) {
        msgEndpoint.closeSessions(user -> user.getId().toString().equals(event.getId()), ACCESS_CHANGED);
    }

    /** Deconnexion : seulement les connexions ouvertes avec cette session. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onLogout(UserSessionInvalidationEvent event) {
        msgEndpoint.closeSessions(user -> user.getSessionId().equals(event.getId()), ACCESS_CHANGED);
    }

    /**
     * Changement de role. Les tableaux de bord enregistrent la fiche de l'utilisateur pour ses
     * preferences : sans changement de role, on ne coupe rien.
     */
    @TransactionalEventListener(fallbackExecution = true)
    public void onUserSaved(SaveEntityEvent<?> event) {
        if (event.getEntity() instanceof User user && event.getOldEntity() instanceof User oldUser
                && PortfolioAccess.roleOf(user) != PortfolioAccess.roleOf(oldUser)) {
            // Ce cache n'est sinon vide que plus tard, par la file de messages : l'ancien role servirait encore.
            userAuthDetailsCache.evict(user.getId());
            msgEndpoint.closeSessions(sessionUser -> sessionUser.getId().equals(user.getId()), ACCESS_CHANGED);
        }
    }

    /** Site retire du portefeuille : les connexions des utilisateurs de ce client. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onRelationChanged(RelationActionEvent event) {
        EntityRelation relation = event.getRelation();
        if (narrowsScope(relation, event.getActionType()) && relation.getFrom().getEntityType() == EntityType.CUSTOMER) {
            CustomerId customerId = new CustomerId(relation.getFrom().getId());
            // Avant la coupure : ScopeCacheInvalidationListener peut passer apres cet ecouteur.
            accessScopeService.invalidate(customerId);
            msgEndpoint.closeSessions(user -> customerId.equals(user.getCustomerId()), ACCESS_CHANGED);
        }
    }

    private static boolean narrowsScope(EntityRelation relation, ActionType action) {
        return switch (relation.getType()) {
            case PortfolioAccess.CAN_VIEW -> action == ActionType.RELATION_DELETED;
            case PortfolioAccess.EXCLUDED -> action == ActionType.RELATION_ADD_OR_UPDATE;
            default -> false;
        };
    }

}
