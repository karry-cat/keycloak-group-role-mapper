package com.karry;

import com.google.auto.service.AutoService;
import org.jboss.logging.Logger;
import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.ClientSessionContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ProtocolMapperModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.protocol.ProtocolMapper;
import org.keycloak.protocol.oidc.mappers.AbstractOIDCProtocolMapper;
import org.keycloak.protocol.oidc.mappers.OIDCAccessTokenMapper;
import org.keycloak.protocol.oidc.mappers.OIDCAttributeMapperHelper;
import org.keycloak.protocol.oidc.mappers.OIDCIDTokenMapper;
import org.keycloak.protocol.oidc.mappers.TokenIntrospectionTokenMapper;
import org.keycloak.protocol.oidc.mappers.UserInfoTokenMapper;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.representations.IDToken;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;

/**
 * Emits a {@code tenant -> [client roles]} claim built from the user's group
 * memberships and the client-role mappings of those groups.
 *
 * <p>The mapper is intentionally a thin adapter: it resolves the role-source client,
 * delegates the algorithm to {@link GroupRoleResolver}, and writes the claim. It never
 * infers the role namespace from the request, because the client that requests a token
 * and the client that defines the roles are not necessarily the same one (direct access
 * grants, impersonation and token exchange all mint tokens for the requesting client).</p>
 *
 * <p>Configuration and its defaults are documented in {@code doc/mapper-reference.md}.</p>
 */
@AutoService(ProtocolMapper.class)
public class GroupRolesProtocolMapper extends AbstractOIDCProtocolMapper
        implements OIDCAccessTokenMapper, OIDCIDTokenMapper, UserInfoTokenMapper, TokenIntrospectionTokenMapper {

    public static final String PROVIDER_ID = "group-roles-mapper";

    private static final Logger LOG = Logger.getLogger(GroupRolesProtocolMapper.class);

    private static final List<ProviderConfigProperty> CONFIG_PROPERTIES =
            Collections.unmodifiableList(buildConfigProperties());

    @Override
    public String getDisplayCategory() {
        return TOKEN_MAPPER_CATEGORY;
    }

    @Override
    public String getDisplayType() {
        return "Group Roles";
    }

    @Override
    public String getHelpText() {
        return "Maps the client roles assigned to the user's groups into a "
                + "Map<tenant, List<roleName>> claim, for example "
                + "{\"acme-corp\": [\"admin\"], \"globex\": [\"viewer\"]}.";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return CONFIG_PROPERTIES;
    }

    @Override
    public String getId() {
        return PROVIDER_ID;
    }

    @Override
    protected void setClaim(IDToken token, ProtocolMapperModel mappingModel,
                            UserSessionModel userSession, KeycloakSession session,
                            ClientSessionContext clientSessionCtx) {

        GroupRolesConfig config = GroupRolesConfig.from(mappingModel);

        ClientModel roleClient = resolveRoleClient(config, userSession, clientSessionCtx);
        if (roleClient == null) {
            // Misconfiguration is reported by resolveRoleClient; never fail token issuance over it.
            return;
        }

        SortedMap<String, List<String>> groupRoles =
                new GroupRoleResolver(config).resolve(userSession.getUser(), roleClient);

        if (groupRoles.isEmpty() && config.omitWhenEmpty()) {
            return;
        }

        putClaim(token.getOtherClaims(), config.claimName(), groupRoles);

        if (LOG.isDebugEnabled()) {
            LOG.debugf("Group Roles mapper: user=%s, roleClient=%s, claim=%s, tenants=%d",
                    userSession.getUser().getUsername(), roleClient.getClientId(),
                    config.claimName(), groupRoles.size());
        }
    }

    /**
     * Resolves the client whose role namespace is read.
     *
     * <p>When {@code role.client.id} is configured it wins, regardless of who requested
     * the token. Otherwise the client the token is issued to ({@code azp}) is used, which
     * is the only sensible default for single-client realms.</p>
     */
    private ClientModel resolveRoleClient(GroupRolesConfig config, UserSessionModel userSession,
                                          ClientSessionContext clientSessionCtx) {
        RealmModel realm = userSession.getRealm();

        if (!config.usesTokenClient()) {
            ClientModel configured = realm.getClientByClientId(config.roleClientId());
            if (configured == null) {
                LOG.warnf("Group Roles mapper: role source client '%s' does not exist in realm '%s'; "
                                + "the '%s' claim will not be added.",
                        config.roleClientId(), realm.getName(), config.claimName());
            }
            return configured;
        }

        AuthenticatedClientSessionModel clientSession =
                clientSessionCtx == null ? null : clientSessionCtx.getClientSession();
        ClientModel tokenClient = clientSession == null ? null : clientSession.getClient();

        if (tokenClient == null) {
            LOG.debugf("Group Roles mapper: no client session available and no role source client "
                    + "configured in realm '%s'; skipping the '%s' claim.",
                    realm.getName(), config.claimName());
        }
        return tokenClient;
    }

    /**
     * Writes a claim, supporting nested names such as {@code app.group_roles} where each
     * dot starts a new object. An existing non-object value on the path is replaced.
     */
    @SuppressWarnings("unchecked")
    private static void putClaim(Map<String, Object> claims, String claimName, Object value) {
        String[] path = claimName.split("\\.");

        Map<String, Object> target = claims;
        for (int i = 0; i < path.length - 1; i++) {
            Object existing = target.get(path[i]);
            if (!(existing instanceof Map)) {
                existing = new LinkedHashMap<String, Object>();
                target.put(path[i], existing);
            }
            target = (Map<String, Object>) existing;
        }
        target.put(path[path.length - 1], value);
    }

    private static List<ProviderConfigProperty> buildConfigProperties() {
        List<ProviderConfigProperty> properties = new ArrayList<>();

        ProviderConfigProperty claimName = new ProviderConfigProperty(
                OIDCAttributeMapperHelper.TOKEN_CLAIM_NAME,
                OIDCAttributeMapperHelper.TOKEN_CLAIM_NAME_LABEL,
                OIDCAttributeMapperHelper.TOKEN_CLAIM_NAME_TOOLTIP,
                ProviderConfigProperty.STRING_TYPE,
                GroupRolesConfig.DEFAULT_CLAIM_NAME);
        claimName.setRequired(true);
        properties.add(claimName);

        properties.add(new ProviderConfigProperty(
                GroupRolesConfig.ROLE_CLIENT_ID,
                "Role source client",
                "Client whose client roles are read from the user's groups. "
                        + "Leave empty to use the client the token is issued to (azp). "
                        + "Set this when a service client mints the token on behalf of the user.",
                ProviderConfigProperty.CLIENT_LIST_TYPE,
                null));

        properties.add(new ProviderConfigProperty(
                GroupRolesConfig.TENANT_DEPTH,
                "Tenant group depth",
                "How many parent groups above the user's group the tenant key is read from. "
                        + "0 = the group itself, 1 = its parent (default). "
                        + "Memberships without an ancestor at this depth are skipped.",
                ProviderConfigProperty.INTEGER_TYPE,
                String.valueOf(GroupRolesConfig.DEFAULT_TENANT_DEPTH)));

        properties.add(new ProviderConfigProperty(
                GroupRolesConfig.TENANT_ATTRIBUTE,
                "Tenant attribute",
                "Optional group attribute holding the tenant key, for example 'slug'. "
                        + "Read from the group at the configured depth and falls back to the group "
                        + "name when the attribute is absent. Leave empty to always use the group name.",
                ProviderConfigProperty.STRING_TYPE,
                null));

        properties.add(new ProviderConfigProperty(
                GroupRolesConfig.INCLUDE_INHERITED_ROLES,
                "Include inherited roles",
                "Also read client roles assigned to ancestor groups of the user's group. "
                        + "Off by default, so only roles on the user's own group count.",
                ProviderConfigProperty.BOOLEAN_TYPE,
                "false"));

        properties.add(new ProviderConfigProperty(
                GroupRolesConfig.OMIT_WHEN_EMPTY,
                "Omit claim when empty",
                "Do not add the claim at all when the user holds no group roles. "
                        + "When disabled, an empty object is emitted instead.",
                ProviderConfigProperty.BOOLEAN_TYPE,
                "true"));

        OIDCAttributeMapperHelper.addIncludeInTokensConfig(properties, GroupRolesProtocolMapper.class);

        return properties;
    }
}
