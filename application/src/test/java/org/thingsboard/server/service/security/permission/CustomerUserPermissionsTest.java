/**
 * Copyright © 2016-2026 The Thingsboard Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.thingsboard.server.service.security.permission;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.thingsboard.server.common.data.Customer;
import org.thingsboard.server.common.data.Device;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.id.CustomerId;
import org.thingsboard.server.common.data.id.DeviceId;
import org.thingsboard.server.common.data.id.TenantId;
import org.thingsboard.server.common.data.id.UserId;
import org.thingsboard.server.common.data.security.Authority;
import org.thingsboard.server.service.security.model.SecurityUser;
import org.thingsboard.server.service.security.scope.AccessScopeService;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CustomerUserPermissionsTest {

    @Mock
    AccessScopeService accessScopeService;

    CustomerUserPermissions permissions;

    final TenantId tenantId = new TenantId(UUID.randomUUID());

    @BeforeEach
    void setUp() {
        permissions = new CustomerUserPermissions(accessScopeService);
    }

    private SecurityUser customerUser(CustomerId customerId) {
        SecurityUser u = new SecurityUser(new UserId(UUID.randomUUID()));
        u.setAuthority(Authority.CUSTOMER_USER);
        u.setTenantId(tenantId);
        u.setCustomerId(customerId);
        return u;
    }

    private Device device(CustomerId owner) {
        Device d = new Device(new DeviceId(UUID.randomUUID()));
        d.setTenantId(tenantId);
        d.setCustomerId(owner);
        return d;
    }

    private PermissionChecker deviceChecker() {
        Optional<PermissionChecker> c = permissions.getPermissionChecker(Resource.DEVICE);
        assertThat(c).isPresent();
        return c.get();
    }

    private PermissionChecker customerChecker() {
        Optional<PermissionChecker> c = permissions.getPermissionChecker(Resource.CUSTOMER);
        assertThat(c).isPresent();
        return c.get();
    }

    private Customer customer(CustomerId id) {
        Customer c = new Customer(id);
        c.setTenantId(tenantId);
        return c;
    }

    @Test
    @SuppressWarnings("unchecked")
    void scopedReadAllowedWhenInScope() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        CustomerId site = new CustomerId(UUID.randomUUID());
        Device d = device(site);
        when(accessScopeService.isReadOnly(user)).thenReturn(true);
        when(accessScopeService.canView(user, site)).thenReturn(true);

        assertThat(deviceChecker().hasPermission(user, Operation.READ, d.getId(), d)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scopedReadDeniedWhenOutOfScope() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        CustomerId site = new CustomerId(UUID.randomUUID());
        Device d = device(site);
        when(accessScopeService.isReadOnly(user)).thenReturn(true);
        when(accessScopeService.canView(user, site)).thenReturn(false);

        assertThat(deviceChecker().hasPermission(user, Operation.READ, d.getId(), d)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scopedWriteAlwaysDenied() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        CustomerId site = new CustomerId(UUID.randomUUID());
        Device d = device(site);
        when(accessScopeService.isReadOnly(user)).thenReturn(true);
        lenient().when(accessScopeService.canView(user, site)).thenReturn(true);

        assertThat(deviceChecker().hasPermission(user, Operation.WRITE, d.getId(), d)).isFalse();
        assertThat(deviceChecker().hasPermission(user, Operation.READ_CREDENTIALS, d.getId(), d)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyUserBehavesLikeEquality() {
        CustomerId own = new CustomerId(UUID.randomUUID());
        SecurityUser user = customerUser(own);
        Device mine = device(own);
        when(accessScopeService.isReadOnly(user)).thenReturn(false);
        when(accessScopeService.canView(user, own)).thenReturn(true);

        // legacy garde l'écriture sur ses propres entités
        assertThat(deviceChecker().hasPermission(user, Operation.WRITE, mine.getId(), mine)).isTrue();
    }

    // ── I3 : accès à l'entité CUSTOMER d'un site visible ─────────────────────────────────
    //
    // Un PARTY doit pouvoir LIRE l'entité customer d'un site qu'il peut voir (titre/adresse pour
    // les widgets), même si ce n'est pas son propre customer. L'écriture reste own-customer only.

    @Test
    @SuppressWarnings("unchecked")
    void partyCanReadInScopeSiteCustomer() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        CustomerId site = new CustomerId(UUID.randomUUID());
        Customer siteEntity = customer(site);
        when(accessScopeService.canView(user, site)).thenReturn(true);

        assertThat(customerChecker().hasPermission(user, Operation.READ, site, siteEntity)).isTrue();
        assertThat(customerChecker().hasPermission(user, Operation.READ_ATTRIBUTES, site, siteEntity)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void partyCannotReadOutOfScopeCustomer() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        CustomerId site = new CustomerId(UUID.randomUUID());
        Customer siteEntity = customer(site);
        when(accessScopeService.canView(user, site)).thenReturn(false);

        assertThat(customerChecker().hasPermission(user, Operation.READ, site, siteEntity)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void readOwnCustomerAlwaysAllowed() {
        CustomerId own = new CustomerId(UUID.randomUUID());
        SecurityUser user = customerUser(own);
        Customer ownEntity = customer(own);
        // own-customer court-circuite : canView n'a pas besoin d'être stubbé (chemin legacy).

        assertThat(customerChecker().hasPermission(user, Operation.READ, own, ownEntity)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void writeOnCustomerAlwaysDenied() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        CustomerId site = new CustomerId(UUID.randomUUID());
        Customer siteEntity = customer(site);
        lenient().when(accessScopeService.canView(user, site)).thenReturn(true);

        // Aucune opération d'écriture n'est enregistrée sur le checker CUSTOMER → refus.
        assertThat(customerChecker().hasPermission(user, Operation.WRITE, site, siteEntity)).isFalse();
    }

    // Les attributs d'un compte sont posés par l'administration : son titulaire les lit,
    // sans pouvoir les écrire. Il garde la main sur sa fiche (nom, langue, mot de passe).
    @Test
    @SuppressWarnings("unchecked")
    void customerUserCannotWriteOwnAttributes() {
        SecurityUser user = customerUser(new CustomerId(UUID.randomUUID()));
        User self = new User(user);
        PermissionChecker checker = permissions.getPermissionChecker(Resource.USER).orElseThrow();

        assertThat(checker.hasPermission(user, Operation.WRITE_ATTRIBUTES, self.getId(), self)).isFalse();
        assertThat(checker.hasPermission(user, Operation.READ_ATTRIBUTES, self.getId(), self)).isTrue();
        assertThat(checker.hasPermission(user, Operation.WRITE, self.getId(), self)).isTrue();
    }
}
