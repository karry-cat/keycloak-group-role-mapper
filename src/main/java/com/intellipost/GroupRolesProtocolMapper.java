package com.intellipost;

import com.google.auto.service.AutoService;
import org.keycloak.models.*;
import org.keycloak.protocol.ProtocolMapper;
import org.keycloak.protocol.oidc.mappers.*;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.representations.IDToken;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@AutoService(ProtocolMapper.class)
public class GroupRolesProtocolMapper extends AbstractOIDCProtocolMapper
        implements OIDCAccessTokenMapper, OIDCIDTokenMapper, UserInfoTokenMapper {

    public static final String PROVIDER_ID = "group-roles-mapper";

    private static final List<ProviderConfigProperty> CONFIG_PROPERTIES = new ArrayList<>();

    static {
        OIDCAttributeMapperHelper.addIncludeInTokensConfig(CONFIG_PROPERTIES,
                GroupRolesProtocolMapper.class);
    }

    @Override
    public String getDisplayCategory() { return TOKEN_MAPPER_CATEGORY; }

    @Override
    public String getDisplayType() { return "Group Roles"; }

    @Override
    public String getHelpText() {
        return "Maps user's group sub-group memberships and their client roles "
                + "into a group_roles claim (Map<orgSlug, List<roleName>>).";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return CONFIG_PROPERTIES;
    }

    @Override
    public String getId() { return PROVIDER_ID; }

    @Override
    protected void setClaim(IDToken token, ProtocolMapperModel mappingModel,
                            UserSessionModel userSession, KeycloakSession session,
                            ClientSessionContext clientSessionCtx) {

        UserModel user = userSession.getUser();
        String clientId = clientSessionCtx.getClientSession()
                .getClient().getClientId();
        ClientModel client = session.getContext().getRealm()
                .getClientByClientId(clientId);

        Map<String, List<String>> groupRoles = new HashMap<>();

        user.getGroupsStream().forEach(group -> {
            GroupModel parent = group.getParent();
            // Only process sub-groups (leaf groups under a top-level org parent)
            if (parent == null || parent.getParent() != null) return;

            String orgSlug = parent.getName();
            List<String> roles = group.getClientRoleMappingsStream(client)
                    .map(RoleModel::getName)
                    .collect(Collectors.toList());

            if (!roles.isEmpty()) {
                groupRoles.merge(orgSlug, new ArrayList<>(roles),
                        (existing, incoming) -> {
                            existing.addAll(incoming);
                            return existing;
                        });
            }
        });

        token.getOtherClaims().put("group_roles", groupRoles);
    }
}
