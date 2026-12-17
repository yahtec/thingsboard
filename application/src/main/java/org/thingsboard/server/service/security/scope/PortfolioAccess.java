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
package org.thingsboard.server.service.security.scope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.relation.RelationTypeGroup;

public final class PortfolioAccess {

    private PortfolioAccess() {
    }

    public static final String CAN_VIEW = "CanView";
    public static final String EXCLUDED = "Excluded";
    public static final RelationTypeGroup RELATION_GROUP = RelationTypeGroup.COMMON;
    public static final String ROLE_FIELD = "portfolioRole";

    public enum Role {
        PARTY, STAFF, ADMIN_OPS, LEGACY
    }

    public static Role roleOf(User user) {
        JsonNode info = user.getAdditionalInfo();
        if (info != null && info.hasNonNull(ROLE_FIELD)) {
            String raw = info.get(ROLE_FIELD).asText();
            for (Role r : Role.values()) {
                if (r.name().equalsIgnoreCase(raw)) {
                    return r;
                }
            }
        }
        return Role.LEGACY;
    }

    /** Remet dans {@code updated} le rôle enregistré dans {@code current}, ou l'absence de rôle. */
    public static void keepRole(User current, User updated) {
        JsonNode role = current.getAdditionalInfo() == null ? null : current.getAdditionalInfo().get(ROLE_FIELD);
        ObjectNode info = updated.getAdditionalInfo() instanceof ObjectNode sent ? sent : JacksonUtil.newObjectNode();
        if (role == null) {
            info.remove(ROLE_FIELD);
        } else {
            info.set(ROLE_FIELD, role);
        }
        updated.setAdditionalInfo(info);
    }
}
