# Troubleshooting

## First, separate two symptoms

Decode the token and look at the claim:

| Observation | Means | Go to |
|---|---|---|
| `group_roles` missing but other custom claims are present | The mapper did not run, or it ran and produced nothing and `claim.omit.when.empty` removed it | Cases A, B, C |
| `group_roles` present as `{}` | The mapper ran but found no role for the role source client | Case B |
| `group_roles` present, a tenant or role is missing | Resolution picked the wrong group or the wrong mappings | Cases C, D |
| No custom claims at all | You are looking at a stale token or the wrong realm/client | Case E |
| The mapper is not offered in the admin console | The provider JAR is not loaded | Case F |

Check `azp` in the same token. It tells you which client Keycloak issued the token to, and that
is the value the mapper uses when no role source client is configured.

## Cases

### A. The claim is missing for the service clients but present for the front end

The mapper lives on a **client-dedicated** client scope (`\<client\>-dedicated`). A dedicated
scope is evaluated only for the client that owns it, so `iot-campus-admin-service` and
`user-service` never run the mapper at all.

Fix: create a realm-level client scope (`group-roles`), move the mapper there, and assign the
scope as default to every client that needs the claim. See
[keycloak-setup.md](keycloak-setup.md).

This is a configuration mistake, not a code path: nothing in the mapper can compensate for not
being invoked.

### B. The claim is present but empty, or the log says the role source client does not exist

Two different causes with the same symptom.

**Wrong role namespace.** `Role source client` is empty, so the mapper reads the roles of the
client the token was issued to. For a token with `azp=iot-campus-admin-service`, that client
owns no group role mappings, so every group looks role-less.

Fix: set `Role source client` to `iot-campus-admin` on the mapper. One instance then serves all
three clients.

**Typo in the role source.** Look for this in the server log:

```
Group Roles mapper: role source client 'iot-campus-admin' does not exist in realm 'my-realm'
```

The client ID is case-sensitive and is the *client ID*, not the display name.

### C. Nothing at all for a user who should have roles

Work down this list; each item maps to one step of the algorithm.

1. **Is the user a direct member of a group?** Membership of a parent group does not imply
   membership of its sub-groups. `UserModel.getGroupsStream()` returns direct memberships only.
2. **Is the tree deep enough for `tenant.depth`?** With the default of `1`, a user whose only
   membership is the tenant group itself (`acme-corp`) is skipped, because that group has no
   parent. Either move the user into a role sub-group or set the depth to `0`.
3. **Are the roles on the group the user belongs to?** `getClientRoleMappingsStream()` returns
   mappings set **directly** on that group. Roles mapped to the parent tenant group are not
   inherited unless `roles.inherited` is enabled.
4. **Is the role mapped for the right client?** A role mapped on `other-client` is invisible to
   a mapper whose role source is `iot-campus-admin`.
5. **Is the group name blank?** A blank tenant key skips the membership.

### D. A role is missing from an otherwise correct claim

- The role is granted **directly to the user**, not to the group. The mapper reads group
  mappings only. This is deliberate: a claim that mixes direct and group-granted roles can no
  longer be read as "what this tenant grants".
- The role is reached through a **composite**. Composites are not expanded; the claim contains
  the role names actually mapped to the group.
- The role is mapped on a **sibling** sub-group. Only groups the user belongs to contribute.

### E. The claim does not change after editing groups

Access tokens are snapshots. A token issued before the change keeps its old claim until it
expires or is refreshed. This is inherent to stateless authorization, not a mapper bug. Either
shorten the access-token lifespan or accept the staleness window.

Also confirm you are decoding a freshly issued token — many tools cache the last response.

### F. The mapper is not listed in the admin console

1. The JAR must be in `$KEYCLOAK_HOME/providers/` on **every** node, before the server starts.
2. `kc.sh build` must run after copying the JAR. Starting with `--optimized` skips the build and
   therefore skips the provider.
3. The JAR must be compiled against the running Keycloak version. Check `META-INF/services/` in
   the JAR; it must contain `com.karry.GroupRolesProtocolMapper`.
4. Confirm the server picked it up: the provider ID is `group-roles-mapper`, and the mapper
   appears under the *Token mapper* category.

## Inspecting the claim

The admin console has a safe way to test without any client: **Clients → \<client\> → Client
scopes → Evaluate**, pick the client and a user, then read the generated access token.

That view uses the client's effective scopes, so it distinguishes "scope not assigned" from
"scope assigned but nothing resolved". Evaluate both the front-end client and one service client
and compare the claim — they must be identical for the same user.

For a real token, decode it with any JWT tool; the claim is inside the signed payload, there is
no separate API.

## Log lines worth knowing

| Log line | Level | Meaning |
|---|---|---|
| `role source client '…' does not exist in realm '…'` | WARN | Typo or wrong realm; no claim is emitted |
| `'tenant.depth' is not a number` | WARN | Invalid configuration; depth 1 is used |
| `'tenant.depth' must not be negative` | WARN | Invalid configuration; depth 1 is used |
| `no client session available and no role source client configured` | DEBUG | The token had no client session; no claim is emitted |
| `Group Roles mapper: user=… roleClient=… tenants=…` | DEBUG | Normal resolution summary; enable DEBUG for this class to see it |

Warnings are emitted per token issuance. A configuration error is therefore visible immediately
in the log rather than silently producing empty claims.
