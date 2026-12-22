// SPDX-FileCopyrightText: Copyright The Thingsboard Authors
// SPDX-License-Identifier: Apache-2.0
package org.thingsboard.server.service.ws;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.websocket.servlet.WebSocketServletAutoConfiguration;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.server.cache.limits.RateLimitService;
import org.thingsboard.server.cache.usersUpdateTime.UsersSessionInvalidationCaffeineCache;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.UserAuthDetails;
import org.thingsboard.server.common.data.audit.ActionType;
import org.thingsboard.server.common.data.id.CustomerId;
import org.thingsboard.server.common.data.id.EntityId;
import org.thingsboard.server.common.data.id.TenantId;
import org.thingsboard.server.common.data.id.UserId;
import org.thingsboard.server.common.data.relation.EntityRelation;
import org.thingsboard.server.common.data.security.Authority;
import org.thingsboard.server.common.data.security.event.UserCredentialsInvalidationEvent;
import org.thingsboard.server.common.data.security.event.UserSessionInvalidationEvent;
import org.thingsboard.server.common.data.security.model.JwtSettings;
import org.thingsboard.server.config.WebSocketConfiguration;
import org.thingsboard.server.controller.plugin.TbWebSocketHandler;
import org.thingsboard.server.dao.eventsourcing.RelationActionEvent;
import org.thingsboard.server.dao.eventsourcing.SaveEntityEvent;
import org.thingsboard.server.dao.relation.RelationService;
import org.thingsboard.server.dao.tenant.TbTenantProfileCache;
import org.thingsboard.server.dao.user.UserService;
import org.thingsboard.server.service.security.auth.DefaultTokenOutdatingService;
import org.thingsboard.server.service.security.auth.TokenOutdatingService;
import org.thingsboard.server.service.security.auth.jwt.JwtAuthenticationProvider;
import org.thingsboard.server.service.security.auth.jwt.settings.JwtSettingsService;
import org.thingsboard.server.service.security.model.SecurityUser;
import org.thingsboard.server.service.security.model.UserPrincipal;
import org.thingsboard.server.service.security.model.token.JwtTokenFactory;
import org.thingsboard.server.service.security.scope.AccessScopeService;
import org.thingsboard.server.service.security.scope.DefaultAccessScopeService;
import org.thingsboard.server.service.security.scope.PortfolioAccess;
import org.thingsboard.server.service.user.cache.DefaultUserAuthDetailsCache;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Une connexion WebSocket n'est authentifiee qu'a son ouverture : quand les droits de
 * l'utilisateur sont retires ou reduits, elle doit etre coupee.
 *
 * <p>Vrai Tomcat, vrais jetons, vrais evenements Spring et vraies sockets. Seuls la base
 * (utilisateurs, relations) et le traitement des commandes sont simules : ce dernier repond
 * {@code pong}, ce qui montre si le serveur sert encore la connexion.</p>
 */
class WebSocketSessionRevocationTest {

    private static final int SERVICE_RESTARTED = 1012;
    private static final int SERVER_ERROR = 1011;
    private static final String COMMAND = "{\"cmds\":[{\"type\":\"ENTITY_COUNT_UNSUBSCRIBE\",\"cmdId\":1}]}";
    private static final String PONG = "pong";

    private static final TenantId TENANT_ID = TenantId.fromUUID(UUID.randomUUID());

    private static final Map<UserId, User> USERS = new ConcurrentHashMap<>();
    private static final List<EntityRelation> RELATIONS = new CopyOnWriteArrayList<>();
    private static final Map<UserId, WebSocketSessionRef> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<UserId, AtomicInteger> COMMANDS = new ConcurrentHashMap<>();
    private static final Map<UserId, Runnable> ON_CLOSED = new ConcurrentHashMap<>();

    private static AnnotationConfigServletWebServerApplicationContext ctx;

    private final List<RawWebSocketClient> clients = new ArrayList<>();

    @BeforeAll
    static void startServer() {
        ctx = new AnnotationConfigServletWebServerApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "service.type", "monolith",
                "server.port", "0")));
        ctx.register(ServerConfig.class);
        ctx.refresh();
    }

    @AfterAll
    static void stopServer() {
        ctx.close();
    }

    @AfterEach
    void closeClients() throws IOException {
        for (RawWebSocketClient client : clients) {
            client.close();
        }
    }

    @Test
    void credentialsInvalidation_closesEverySocketOfThatUserOnly() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), null);
        SecurityUser colleague = customerUser(user.getCustomerId(), null);
        RawWebSocketClient desktop = connect(user);
        RawWebSocketClient phone = connect(anotherLoginOf(user));
        RawWebSocketClient other = connect(colleague);

        ctx.publishEvent(new UserCredentialsInvalidationEvent(user.getId()));

        assertClosed(desktop);
        assertClosed(phone);
        assertServed(other);
    }

    @Test
    void credentialsInvalidation_tokenIsAlreadyRefusedWhenSocketCloses() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), null);
        String token = tokenOf(user);
        RawWebSocketClient client = connect(token);
        AtomicBoolean outdatedAtClose = new AtomicBoolean();
        TokenOutdatingService tokenOutdatingService = ctx.getBean(TokenOutdatingService.class);
        ON_CLOSED.put(user.getId(), () -> outdatedAtClose.set(tokenOutdatingService.isOutdated(token, user.getId())));
        awaitNextSecond(); // la date d'emission d'un jeton est a la seconde pres

        ctx.publishEvent(new UserCredentialsInvalidationEvent(user.getId()));

        assertClosed(client);
        assertThat(outdatedAtClose).as("jeton perime avant la coupure").isTrue();
        assertThat(open(token).read().closeCode()).as("reconnexion refusee").isEqualTo(SERVER_ERROR);
    }

    @Test
    void logout_closesOnlyThatLogin() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), null);
        SecurityUser otherLogin = anotherLoginOf(user);
        RawWebSocketClient loggedOut = connect(user);
        RawWebSocketClient stillLoggedIn = connect(otherLogin);

        ctx.publishEvent(new UserSessionInvalidationEvent(user.getSessionId()));

        assertClosed(loggedOut);
        assertServed(stillLoggedIn);
    }

    @Test
    void clientIgnoringTheCloseFrame_isNoLongerServed() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), null);
        RawWebSocketClient hostile = connect(user);

        ctx.publishEvent(new UserCredentialsInvalidationEvent(user.getId()));
        int servedBefore = COMMANDS.get(user.getId()).get();
        assertClosed(hostile);

        hostile.send(COMMAND);

        assertThat(hostile.read()).as("reponse du serveur").isNull();
        assertThat(COMMANDS.get(user.getId())).as("commandes traitees").hasValue(servedBefore);
    }

    @Test
    void clientNotReading_doesNotBlockTheRevocation() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), null);
        connect(user);
        AtomicBoolean closed = new AtomicBoolean();
        ON_CLOSED.put(user.getId(), () -> closed.set(true));
        String bigMessage = "x".repeat(1_000_000);
        for (int i = 0; i < 20; i++) {
            ctx.getBean(WebSocketMsgEndpoint.class).send(SESSIONS.get(user.getId()), 1, bigMessage);
        }
        Thread.sleep(500); // le temps de remplir les tampons : l'envoi en cours est alors bloque

        long start = System.nanoTime();
        ctx.publishEvent(new UserCredentialsInvalidationEvent(user.getId()));

        // Avec CloseStatus.NORMAL, Tomcat attendrait ici la fin de l'envoi bloque, soit plusieurs secondes.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(closed).isTrue();
    }

    @Test
    void roleChange_closesTheSocketAndAppliesTheNewRoleAtOnce() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), PortfolioAccess.Role.STAFF);
        SecurityUser colleague = customerUser(user.getCustomerId(), PortfolioAccess.Role.STAFF);
        CustomerId site = newCustomerId();
        AccessScopeService scopes = ctx.getBean(AccessScopeService.class);
        assertThat(scopes.canView(user, site)).as("STAFF voit le site").isTrue();
        RawWebSocketClient client = connect(user);
        RawWebSocketClient other = connect(colleague);
        AtomicBoolean visibleAtClose = new AtomicBoolean(true);
        ON_CLOSED.put(user.getId(), () -> visibleAtClose.set(scopes.canView(user, site)));

        saveUser(user, PortfolioAccess.Role.PARTY);

        assertClosed(client);
        assertThat(visibleAtClose).as("perimetre de l'ancien role a la coupure").isFalse();
        assertServed(other);
    }

    @Test
    void userSavedWithoutRoleChange_keepsTheSocket() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), PortfolioAccess.Role.PARTY);
        RawWebSocketClient client = connect(user);

        saveUser(user, PortfolioAccess.Role.PARTY);

        assertServed(client);
    }

    @Test
    void siteRemovedFromPortfolio_closesTheSocketsOfThatCustomerOnly() throws Exception {
        SecurityUser party = customerUser(newCustomerId(), PortfolioAccess.Role.PARTY);
        SecurityUser stranger = customerUser(newCustomerId(), PortfolioAccess.Role.PARTY);
        CustomerId site = newCustomerId();
        EntityRelation canView = relation(party.getCustomerId(), site, PortfolioAccess.CAN_VIEW);
        RELATIONS.add(canView);
        AccessScopeService scopes = ctx.getBean(AccessScopeService.class);
        assertThat(scopes.canView(party, site)).as("site visible au depart").isTrue();
        RawWebSocketClient client = connect(party);
        RawWebSocketClient other = connect(stranger);
        AtomicBoolean visibleAtClose = new AtomicBoolean(true);
        ON_CLOSED.put(party.getId(), () -> visibleAtClose.set(scopes.canView(party, site)));

        RELATIONS.remove(canView);
        ctx.publishEvent(new RelationActionEvent(TENANT_ID, canView, ActionType.RELATION_DELETED));

        assertClosed(client);
        assertThat(visibleAtClose).as("ancien perimetre a la coupure").isFalse();
        assertServed(other);
    }

    @Test
    void siteExcludedFromStaff_closesTheSocket() throws Exception {
        SecurityUser staff = customerUser(newCustomerId(), PortfolioAccess.Role.STAFF);
        RawWebSocketClient client = connect(staff);

        ctx.publishEvent(new RelationActionEvent(TENANT_ID,
                relation(staff.getCustomerId(), newCustomerId(), PortfolioAccess.EXCLUDED), ActionType.RELATION_ADD_OR_UPDATE));

        assertClosed(client);
    }

    @ParameterizedTest
    @CsvSource({
            "CanView,  RELATION_ADD_OR_UPDATE",
            "Excluded, RELATION_DELETED",
            "Contains, RELATION_DELETED",
            "Contains, RELATION_ADD_OR_UPDATE"
    })
    void relationChangeThatDoesNotNarrowTheScope_keepsTheSocket(String type, ActionType action) throws Exception {
        SecurityUser user = customerUser(newCustomerId(), PortfolioAccess.Role.PARTY);
        RawWebSocketClient client = connect(user);

        ctx.publishEvent(new RelationActionEvent(TENANT_ID,
                relation(user.getCustomerId(), newCustomerId(), type), action));

        assertServed(client);
    }

    @Test
    void changeInsideTransaction_closesTheSocketOnlyAfterCommit() throws Exception {
        SecurityUser user = customerUser(newCustomerId(), null);
        RawWebSocketClient client = connect(user);
        TransactionTemplate transaction = new TransactionTemplate(ctx.getBean(PlatformTransactionManager.class));

        transaction.executeWithoutResult(status -> {
            ctx.publishEvent(new UserCredentialsInvalidationEvent(user.getId()));
            status.setRollbackOnly();
        });
        assertServed(client);

        transaction.executeWithoutResult(status -> {
            ctx.publishEvent(new UserCredentialsInvalidationEvent(user.getId()));
            assertServed(client);
        });
        assertClosed(client);
    }

    private RawWebSocketClient connect(SecurityUser user) throws IOException {
        return connect(tokenOf(user));
    }

    /** Ouvre une connexion et verifie que le serveur la sert, donc qu'elle est bien enregistree. */
    private RawWebSocketClient connect(String token) throws IOException {
        RawWebSocketClient client = open(token);
        assertServed(client);
        return client;
    }

    private RawWebSocketClient open(String token) throws IOException {
        RawWebSocketClient client = new RawWebSocketClient(ctx.getWebServer().getPort(), token);
        clients.add(client);
        return client;
    }

    private static void assertServed(RawWebSocketClient client) {
        try {
            client.send(COMMAND);
            RawWebSocketClient.Frame frame = client.read();
            assertThat(frame).as("reponse a une commande").isNotNull();
            assertThat(frame.opcode()).as("trame de texte").isEqualTo(RawWebSocketClient.TEXT);
            assertThat(frame.text()).isEqualTo(PONG);
        } catch (IOException e) {
            throw new AssertionError("La connexion devrait etre servie", e);
        }
    }

    private static void assertClosed(RawWebSocketClient client) throws IOException {
        RawWebSocketClient.Frame frame = client.read();
        assertThat(frame).as("trame de fermeture (null = connexion restee ouverte)").isNotNull();
        assertThat(frame.opcode()).as("trame de fermeture").isEqualTo(RawWebSocketClient.CLOSE);
        assertThat(frame.closeCode()).as("code que l'interface traite sans message d'erreur").isEqualTo(SERVICE_RESTARTED);
    }

    private static String tokenOf(SecurityUser user) {
        return ctx.getBean(JwtTokenFactory.class).createAccessJwtToken(user).token();
    }

    private static SecurityUser customerUser(CustomerId customerId, PortfolioAccess.Role role) {
        User user = new User(new UserId(UUID.randomUUID()));
        user.setTenantId(TENANT_ID);
        user.setCustomerId(customerId);
        user.setAuthority(Authority.CUSTOMER_USER);
        user.setEmail(user.getId() + "@example.com");
        USERS.put(user.getId(), withRole(user, role));
        // Comme en vrai, l'utilisateur issu du jeton ne porte pas son role.
        return new SecurityUser(user, true, new UserPrincipal(UserPrincipal.Type.USER_NAME, user.getEmail()));
    }

    private static SecurityUser anotherLoginOf(SecurityUser user) {
        return new SecurityUser(user, true, user.getUserPrincipal());
    }

    private static User withRole(User user, PortfolioAccess.Role role) {
        User copy = new User(user);
        ObjectNode info = JacksonUtil.newObjectNode();
        if (role != null) {
            info.put(PortfolioAccess.ROLE_FIELD, role.name());
        }
        copy.setAdditionalInfo(info);
        return copy;
    }

    /** Publie l'enregistrement comme {@code UserServiceImpl} : type brut, avec l'ancienne fiche. */
    private static void saveUser(SecurityUser user, PortfolioAccess.Role role) {
        User updated = withRole(user, role);
        updated.setPhone("+33100000000");
        User old = USERS.put(user.getId(), updated);
        ctx.publishEvent(SaveEntityEvent.builder()
                .tenantId(TENANT_ID).entity(updated).oldEntity(old).entityId(updated.getId()).created(false).build());
    }

    private static EntityRelation relation(EntityId from, EntityId to, String type) {
        return new EntityRelation(from, to, type, PortfolioAccess.RELATION_GROUP);
    }

    private static CustomerId newCustomerId() {
        return new CustomerId(UUID.randomUUID());
    }

    private static void awaitNextSecond() {
        long second = System.currentTimeMillis() / 1000;
        await().pollInterval(Duration.ofMillis(20)).until(() -> System.currentTimeMillis() / 1000 > second);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebSocketServletAutoConfiguration.class})
    // La coupure est enregistree avant la peremption du jeton : l'ordre ne doit pas dependre du hasard du balayage.
    @Import({WebSocketSessionRevocationListener.class, DefaultTokenOutdatingService.class, UsersSessionInvalidationCaffeineCache.class,
            JwtAuthenticationProvider.class, JwtTokenFactory.class, WebSocketConfiguration.class, TbWebSocketHandler.class,
            DefaultUserAuthDetailsCache.class, DefaultAccessScopeService.class})
    static class ServerConfig {

        @Bean
        WebSocketService webSocketService(ObjectProvider<WebSocketMsgEndpoint> endpoint) {
            WebSocketService service = mock(WebSocketService.class);
            doAnswer(invocation -> {
                WebSocketSessionRef ref = invocation.getArgument(0);
                COMMANDS.computeIfAbsent(ref.getSecurityCtx().getId(), id -> new AtomicInteger()).incrementAndGet();
                endpoint.getObject().send(ref, 1, PONG);
                return null;
            }).when(service).handleCommands(any(), any());
            doAnswer(invocation -> {
                WebSocketSessionRef ref = invocation.getArgument(0);
                SessionEvent event = invocation.getArgument(1);
                UserId userId = ref.getSecurityCtx().getId();
                if (event.getEventType() == SessionEvent.SessionEventType.ESTABLISHED) {
                    SESSIONS.put(userId, ref);
                } else if (event.getEventType() == SessionEvent.SessionEventType.CLOSED) {
                    ON_CLOSED.getOrDefault(userId, () -> {}).run();
                }
                return null;
            }).when(service).handleSessionEvent(any(), any());
            return service;
        }

        @Bean
        UserService userService() {
            UserService service = mock(UserService.class);
            when(service.findUserAuthDetailsByUserId(any(), any()))
                    .thenAnswer(invocation -> new UserAuthDetails(USERS.get(invocation.<UserId>getArgument(1)), true));
            return service;
        }

        @Bean
        RelationService relationService() {
            RelationService service = mock(RelationService.class);
            when(service.findByFromAndType(any(), any(), anyString(), any())).thenAnswer(invocation -> RELATIONS.stream()
                    .filter(relation -> relation.getFrom().equals(invocation.getArgument(1)))
                    .filter(relation -> relation.getType().equals(invocation.getArgument(2)))
                    .toList());
            return service;
        }

        @Bean
        RateLimitService rateLimitService() {
            RateLimitService service = mock(RateLimitService.class);
            when(service.checkRateLimit(any(), any(TenantId.class), any(Object.class))).thenReturn(true);
            return service;
        }

        @Bean
        TbTenantProfileCache tenantProfileCache() {
            return mock(TbTenantProfileCache.class);
        }

        @Bean
        JwtSettingsService jwtSettingsService() {
            JwtSettingsService service = mock(JwtSettingsService.class);
            String signingKey = Base64.getEncoder().encodeToString("0123456789abcdef".repeat(4).getBytes());
            when(service.getJwtSettings()).thenReturn(new JwtSettings(3600, 7200, "test", signingKey));
            return service;
        }

        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }

        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                }
            };
        }

    }

}
