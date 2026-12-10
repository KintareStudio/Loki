# Configuration

## JVM Arguments

Loki supports JVM arguments to enable or disable some behaviour.

Signature verification, chat restrictions, Patchy server blocking and telemetry are enabled by
default. Set the corresponding option to `false` to disable it. Enabling telemetry lets the game
use the API server's telemetry attributes; it does not force telemetry when the server disallows it.

- Select an Authlib-Injector server with the agent argument
  ```
  -javaagent:Loki.jar=https://auth.example.com/authlib-injector
  ```
  Loki follows the selected server's `X-Authlib-Injector-Api-Location` header and metadata.
  Without an advertised Signaling URL, both Minecraft Signaling discovery hosts use
  `/signaling` under the resolved Authlib-Injector URL.
  For Essential, `urlsRedefining.essential` selects a `wss://` endpoint on any host.
  When joining or hosting a world, Loki requests temporary UDP TURN credentials over
  that WebSocket. Kintare Essential authorizes the player and uses Kintare Signaling to
  issue the credentials. The relay does not need its own URL in ALI metadata.
  `urlsRedefining.essentialTurn` can still select an explicit UDP relay using
  `turn:host:port?transport=udp` for deployments using the original unauthenticated
  TURN flow on a restricted network.
  If the agent has no URL argument, `Loki.url` can supply one instead:
  ```
  -DLoki.url=https://drasl.unmojang.org
  ```

- Enable debug mode (increased verbosity)
  ```
  -DLoki.debug=true
  ```

- Enable trace mode (maximum verbosity)
  ```
  -DLoki.trace=true
  ```

- Automatically update Loki in place on startup (skipped when offline)
  ```
  -DLoki.auto_update=true -DLoki.update_repository=owner/repository
  ```
  Set `Loki.update_repository` to the GitHub repository whose releases you trust to run.
  Loki skips the update check if no repository is configured.

- Respect the API server's chat restrictions (default: `true`)
  ```
  -DLoki.chat_restrictions=true
  ```

- Disable the URL factory
  ```
  -DLoki.disable_factory=true
  ```

- Disable username-based profile lookups [^1]
  ```
  -DLoki.disable_profile_lookup=true
  ```

- Ignore a server's declared API server [^3]
  ```
  -DLoki.disable_profile_redirect=true
  ```

- Keep enforcing the texture allowlist on a server that declared no `skinDomains` [^3]
  ```
  -DLoki.strict_texture_domains=true
  ```

- Stop a server declaring its API server to Loki clients [^3]
  ```
  -DLoki.disable_profile_advertise=true
  ```

- Enable Patchy server blocking (default: `true`)
  ```
  -DLoki.enable_patchy=true
  ```

- Allow telemetry according to the API server's attributes (default: `true`)
  ```
  -DLoki.enable_snooper=true
  ```

- Verify signatures (default: `true`): profile properties from 1.7.6, player certificates from 1.19, and chat on 1.19+ servers where `enforce-secure-profile=true` is set in `server.properties` [^2] [^4]
  ```
  -DLoki.enforce_secure_profile=true
  ```
  The upstream option `-DLoki.verify_signatures=true` is also supported. If both options are set, `Loki.enforce_secure_profile` takes precedence.
  On a server, this also tells the Loki clients that join to check as well. [^3]

- Refuse it, whatever a server asks for [^3]
  ```
  -DLoki.enforce_secure_profile=false
  ```
  Set either way, the flag is your answer and a server cannot change it. Left unset, signatures
  are verified on every server.

- Force the applet launcher to re-download the game, for pre-Beta 1.3 applet launchers that lack a "Force Update" option
  ```
  -DLoki.launcher_trigger_update=true
  ```

- Choose which Minecraft version the applet launcher runs, required since applet launchers have no version picker
  ```
  -DLoki.launcher_version=1.5.2
  ```

- Re-enable modded capes with username-based lookups (OptiFine, Cloaks+, etc.)
  ```
  -DLoki.modded_capes=true
  ```

- Replace Minecraft's default Java user agent with the Loki user agent [^5]
  ```
  -DLoki.modify_user_agent=true
  ```

- Re-enable the username validation added in 1.18.2 that kicks usernames containing invalid characters
  ```
  -DLoki.username_validation=true
  ```

## Prefetched API Metadata

Loki reads the API metadata a launcher already fetched, in either of the properties
authlib-injector takes:

```
-Dauthlibinjector.yggdrasil.prefetched=<base64 of the API metadata>
-Dorg.to2mbn.authlibinjector.config.prefetched=<the same, under the older name>
```

It is used in place of fetching that document, so a session can start without waiting on the API
server. Signing keys are still asked of `/publickeys` first; the prefetched document answers when
that endpoint has nothing.

## Changing the Default API Servers

By default, Loki will use Mojang's API servers if none are provided. If you would like, you can change Loki's default API servers by editing `loki.properties` before compiling:

```
authlibInjectorAPIServer=drasl.unmojang.org
authHost=https://authserver.mojang.com
accountHost=https://api.mojang.com
sessionHost=https://sessionserver.mojang.com
servicesHost=https://api.minecraftservices.com
```

You can also override these properties within the build command:
```
ant -DauthlibInjectorAPIServer=https://drasl.unmojang.org/authlib-injector
```

`authlibInjectorAPIServer` is the build-time default when neither the agent argument nor `Loki.url` supplies a URL. Leave it empty for a portable JAR.

If you don't want to recompile Loki, you can instead edit the Loki jar's `META-INF/MANIFEST.MF`:

```
AuthlibInjectorAPIServer: 
AuthHost: https://drasl.unmojang.org/auth
AccountHost: https://drasl.unmojang.org/account
SessionHost: https://drasl.unmojang.org/session
ServicesHost: https://drasl.unmojang.org/services
```

[^1]: Username-based profile lookups allow for displaying textures on offline mode servers.
[^3]: A server can name an API server for Loki clients to resolve profile queries against, so players are visible even when the client and the server do not share an API server. Only profile reads are affected, and only for as long as the client is on that server. Supported on every version Loki supports; on 1.7 and later it travels in the server list ping, below that on the login handshake.
[^4]: Without this, the signature checks return true without looking, which is what lets an API server that does not sign at all work. With it, they are checked against every key the API server publishes — `signaturePublickeys` in authlib-injector metadata, or `profilePropertyKeys` and `playerCertificateKeys` from `/publickeys` — plus Mojang's own key, which authlib bundles up to 1.19.4. Property keys and certificate keys are kept apart: one cannot vouch for the other.
[^2]: This option is **NOT** necessary to ensure the integrity of chat reports made to the API server from clients, and will kick [fallback API server](https://github.com/unmojang/drasl/blob/master/doc/configuration.md) players.

[^5]: This can confirm whether the API server blocks Java connections, for example behind Cloudflare. See [troubleshooting](troubleshooting.md#loki-fails-to-connect-to-my-api-server).
