// SPDX-FileCopyrightText: Copyright The Thingsboard Authors
// SPDX-License-Identifier: Apache-2.0
package org.thingsboard.server.service.entitiy.user;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.rule.engine.api.MailService;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.id.CustomerId;
import org.thingsboard.server.common.data.id.TenantId;
import org.thingsboard.server.common.data.id.UserId;
import org.thingsboard.server.common.data.security.Authority;
import org.thingsboard.server.dao.user.UserService;
import org.thingsboard.server.service.entitiy.TbLogEntityActionService;
import org.thingsboard.server.service.security.system.SystemSecurityService;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DefaultUserServiceTest {

    @Mock
    UserService userService;
    @Mock
    MailService mailService;
    @Mock
    SystemSecurityService systemSecurityService;
    @Mock
    TbLogEntityActionService logEntityActionService;

    DefaultUserService service;

    final TenantId tenantId = new TenantId(UUID.randomUUID());
    final CustomerId customerId = new CustomerId(UUID.randomUUID());
    final UserId userId = new UserId(UUID.randomUUID());

    @BeforeEach
    void setUp() {
        service = new DefaultUserService(userService, mailService, systemSecurityService);
        ReflectionTestUtils.setField(service, "logEntityActionService", logEntityActionService);
        when(userService.saveUser(any(), any())).thenAnswer(call -> call.getArgument(1));
    }

    private User user(UserId id, Authority authority, String additionalInfo) {
        User u = new User(id);
        u.setTenantId(tenantId);
        u.setCustomerId(customerId);
        u.setAuthority(authority);
        u.setAdditionalInfo(additionalInfo == null ? null : JacksonUtil.toJsonNode(additionalInfo));
        return u;
    }

    /** Fiche enregistrée quand {@code author} envoie {@code sent} à la place de {@code stored}. */
    private JsonNode save(String stored, String sent, User author) throws Exception {
        lenient().when(userService.findUserById(tenantId, userId))
                .thenReturn(user(userId, Authority.CUSTOMER_USER, stored));
        return service.save(tenantId, customerId, user(userId, Authority.CUSTOMER_USER, sent), false, null, author)
                .getAdditionalInfo();
    }

    private User customerUser() {
        return user(userId, Authority.CUSTOMER_USER, null);
    }

    @Test
    void customerUserCannotChangeOwnPortfolioRole() throws Exception {
        assertThat(save("{\"portfolioRole\":\"PARTY\"}", "{\"portfolioRole\":\"STAFF\"}", customerUser()))
                .isEqualTo(JacksonUtil.toJsonNode("{\"portfolioRole\":\"PARTY\"}"));
    }

    @Test
    void customerUserCannotGiveHimselfARole() throws Exception {
        assertThat(save("{\"lang\":\"fr_FR\"}", "{\"portfolioRole\":\"STAFF\"}", customerUser()).has("portfolioRole")).isFalse();
        assertThat(save(null, "{\"portfolioRole\":\"STAFF\"}", customerUser()).has("portfolioRole")).isFalse();
    }

    @Test
    void customerUserCannotDropOwnRole() throws Exception {
        JsonNode party = JacksonUtil.toJsonNode("{\"portfolioRole\":\"PARTY\"}");
        for (String sent : new String[]{null, "{}", "\"x\""}) {
            assertThat(save("{\"portfolioRole\":\"PARTY\"}", sent, customerUser())).isEqualTo(party);
        }
    }

    @Test
    void customerUserKeepsControlOfOtherFields() throws Exception {
        JsonNode saved = save("{\"portfolioRole\":\"PARTY\"}",
                "{\"portfolioRole\":\"PARTY\",\"defaultDashboardFullscreen\":true}", customerUser());
        assertThat(saved).isEqualTo(JacksonUtil.toJsonNode("{\"portfolioRole\":\"PARTY\",\"defaultDashboardFullscreen\":true}"));
    }

    @Test
    void tenantAdminChangesPortfolioRole() throws Exception {
        User admin = user(new UserId(UUID.randomUUID()), Authority.TENANT_ADMIN, null);
        assertThat(save("{\"portfolioRole\":\"PARTY\"}", "{\"portfolioRole\":\"STAFF\"}", admin).get("portfolioRole").asText())
                .isEqualTo("STAFF");
    }

    @Test
    void saveWithoutResponsibleUserIsUntouched() throws Exception {
        // connexion OAuth2 : le service est appelé sans utilisateur responsable
        assertThat(save("{\"portfolioRole\":\"PARTY\"}", "{\"lang\":\"fr_FR\"}", null))
                .isEqualTo(JacksonUtil.toJsonNode("{\"lang\":\"fr_FR\"}"));
    }
}
