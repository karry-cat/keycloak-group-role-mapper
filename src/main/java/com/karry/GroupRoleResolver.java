package com.karry;

import org.keycloak.models.ClientModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;

import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Turns a user's group memberships into a {@code tenant -> [role]} map.
 *
 * <p>Depends only on the Keycloak model interfaces, never on the request context, so it
 * is unit testable with mocks and has no hidden dependency on which client happens to
 * be asking for the token.</p>
 *
 * <p>Guarantees of the returned map: tenant keys and role names are sorted, roles are
 * de-duplicated (a user in two role sub-groups of the same tenant gets each role once),
 * and tenants without roles are absent.</p>
 */
final class GroupRoleResolver {

    private final GroupRolesConfig config;

    GroupRoleResolver(GroupRolesConfig config) {
        this.config = config;
    }

    /**
     * @param user       the authenticated user
     * @param roleClient the client whose role namespace is read; must not be {@code null}
     * @return tenant key to sorted role names; never {@code null}, may be empty
     */
    SortedMap<String, List<String>> resolve(UserModel user, ClientModel roleClient) {
        SortedMap<String, SortedSet<String>> merged = new TreeMap<>();

        user.getGroupsStream().forEach(group -> {
            GroupModel tenantGroup = ancestor(group, config.tenantDepth());
            if (tenantGroup == null) {
                // The membership is too shallow for the configured depth: skip rather than guess.
                return;
            }

            String tenant = tenantKey(tenantGroup);
            if (tenant == null || tenant.isBlank()) {
                return;
            }

            SortedSet<String> roles = collectRoles(group, roleClient);
            if (!roles.isEmpty()) {
                merged.computeIfAbsent(tenant, key -> new TreeSet<>()).addAll(roles);
            }
        });

        SortedMap<String, List<String>> result = new TreeMap<>();
        merged.forEach((tenant, roles) -> result.put(tenant, List.copyOf(roles)));
        return Collections.unmodifiableSortedMap(result);
    }

    private String tenantKey(GroupModel tenantGroup) {
        String attribute = config.tenantAttribute();
        if (attribute != null) {
            String value = tenantGroup.getFirstAttribute(attribute);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
            // Fall through to the name: a missing attribute must not silently drop a tenant.
        }

        String name = tenantGroup.getName();
        return name == null ? null : name.trim();
    }

    private SortedSet<String> collectRoles(GroupModel group, ClientModel roleClient) {
        SortedSet<String> roles = new TreeSet<>();

        for (GroupModel current = group; current != null;
             current = config.includeInheritedRoles() ? current.getParent() : null) {
            current.getClientRoleMappingsStream(roleClient)
                    .map(RoleModel::getName)
                    .filter(name -> name != null && !name.isBlank())
                    .forEach(roles::add);
        }

        return roles;
    }

    /**
     * Walks {@code depth} parents up from {@code group}.
     *
     * @return the ancestor, or {@code null} when the tree is shallower than {@code depth}
     */
    private static GroupModel ancestor(GroupModel group, int depth) {
        GroupModel current = group;
        for (int i = 0; i < depth && current != null; i++) {
            current = current.getParent();
        }
        return current;
    }
}
