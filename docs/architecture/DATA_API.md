# Data, image and navigation APIs

This page covers the APIs in `com.mav.marquee.data`, `.image`, `.ui.nav` and
`.ui.components`.

## Session (`data.Session`, object)

| Member | Notes |
|---|---|
| `serverUrl` | Base URL with no trailing slash. `normalizeUrl` adds `http://` when the scheme is missing, and `:8096` when the port is missing. |
| `accessToken` | The user's token. **Never log it.** |
| `userId`, `userName` | The signed-in user. |
| `deviceId` | A stable random per-install ID, sent in the `Authorization` header. |
| `isLoggedIn` | True when the server URL, token and user are all set. |
| `serverId` | The server's public Id, or empty while unknown. Stored at sign-in; older sessions learn it from the `ServerId` in Home's `/Users/Me` answer. |
| `httpClient` | The shared OkHttp client (keep-alive pool). It adds the MediaBrowser `Authorization` header to every request whose URL starts with `serverUrl` and has no header yet. |
| `authorizationHeader()` | `MediaBrowser Client="Marquee", Device=…, DeviceId=…, Version=…, Token=…` |
| `init(context)`, `setServer(url, id?)`, `login(url, token, userId, name, id?)`, `logout()` | `setServer` drops the token when the address changes. Persistence is described in [../../PRIVACY.md](../../PRIVACY.md). |

`Session.init` runs in `MarqueeApplication.onCreate`, before any Activity starts.

### Changing the address (`data.ServerMove`, `data.ServerSignIn`)

`ServerMove.move(address)` backs Settings → *Change server address*. It resolves
the address like the sign-in screen, compares public server Ids, and returns:

- `Moved`: same Id, and the new address accepted the token. The session now uses
  the new address. The caller drops cached screens and opens Home.
- `SignIn(base, info, reason)`: another server, no known Id, or a rejected token.
  The user signs in through `ServerSignIn`.
- `Unchanged`: the address is already in use.

Only `Moved` changes the session. The token is sent only after the Ids match.
Redirects are not followed, and leaving `https://` requires typing `http://`.
`ServerSignIn(base, id)` makes the sign-in calls against an address that need not
be the session's, always without the current token.

## JellyfinRepository (`data.JellyfinRepository`, object)

All functions are main-safe `suspend` functions; IO and JSON work happen off the
main thread. Failures throw `IOException` or `HttpException(code)`. List calls
request `enableImageTypes=Primary,Backdrop,Logo,Thumb&imageTypeLimit=1`, and the
results carry BlurHashes in `Item.imageBlurHashes`.

| Call | Returns | Notes |
|---|---|---|
| `publicInfo(serverUrl)` | `PublicSystemInfo` | Unauthenticated probe used by the server step. |
| `publicUsers()` | `List<UserDto>` | Can be empty when the server hides users. Sign-in then needs a typed username or Quick Connect. |
| `authenticateByName(user, pw)` | `AuthResult` | Persists the session. The password is never stored. |
| `quickConnectEnabled()`, `quickConnectInitiate()`, `quickConnectState(secret)`, `quickConnectAuthenticate(secret)` | | Show the `code` large, keep the `secret` private, and poll about every 1.5 s. |
| `currentUser()` | `UserDto` | `/Users/Me` (avatar tag). |
| `views()` | `List<Item>` | The user's libraries (`collectionType` movies, tvshows, boxsets, music, …). |
| `items(ItemQuery)` / `itemIds(ItemQuery)` | `ItemsResult` | Generic `/Items` with parent, types, sort, paging, filters (played, unplayed, favourite, resumable), genres, years, person, search term and name prefix or A–Z bounds. `itemIds` returns IDs only, which is used for stable shuffles. |
| `resume(limit, parentId?)`, `nextUp(limit, seriesId?, includeResumable)`, `latest(parentId, limit, types?)` | `List<Item>` | Home shelves. |
| `item(id, fields)` | `Item` | Detail: people, media sources and streams, chapters, taglines, trailers. |
| `seasons(seriesId)`, `episodes(seriesId, seasonId?, startItemId?)`, `similar(id, limit)`, `specialFeatures(id)`, `localTrailers(id)`, `children(parentId, …)` | `List<Item>` | |
| `person(id)`, `itemsWithPerson(personId)`, `search(term, limit, types)`, `searchPeople(term)`, `genres(parentId, types?)`, `yearsInLibrary(parentId, types?)` | | |
| `setFavorite(id, bool)`, `setPlayed(id, bool)` | `UserData` | Detail applies these optimistically and rolls back on failure. |
| `logout()` | | Fire-and-forget server logout. The local session is always cleared. |

`Item` helpers: `isPlayable`, `resumeMs`, `runtimeMs`, `progress` (0..1) and
`episodeLabel` ("S1 · E3").

### Home and catalogue

- `HomeRepository`: `cached(ctx)` returns the disk snapshot; `fetch(ctx, publish)`
  refreshes every shelf in parallel and persists the result. `publish` receives
  Continue Watching and Next Up before the catalogue is ready. A shelf whose
  request failed keeps its saved contents; only an empty answer removes it.
  Unchanged content comes back as the same instances. A lean first-screen
  snapshot is stored separately, so startup can draw without parsing everything.
- `ServerStatus`: every JSON call and player probe reports whether the server
  answered. Screens that failed to load observe `recovered` and try again.
  `HomeController.keepConnected` runs the retry loop (2, 5, 15, then every 30 s,
  and at once when the network returns) while the app is in front.
- `CatalogIndex.classify/rows` are pure functions that are safe to call on a
  worker thread. They build origin and language shelves (for example "Korean
  Shows & Movies", "Hindi & Indian Cinema", "British", "Japanese & Anime") and
  genre shelves from audio languages, original-title script, production
  locations and studios. Rows with fewer than five items are hidden.
- `CatalogRepository` persists the complete index for each account
  (server + user), with lazily loaded first-episode audio hints. The index is
  downloaded again only when a one-item query shows a different title count or
  newest date, or after 30 minutes. Other metadata edits can take that long to
  appear.

## Images (`data.ImageUrls`, `image.*`)

- URL builders take pixel sizes: `ImageUrls.poster`, `landscape`, `backdrop`,
  `logo`, `person` and `user`. The standard sizes are listed in
  [IMAGE_SIZES.md](IMAGE_SIZES.md). Use them, so server-side cache pre-warming
  hits.
- `image.RemoteImage(url, modifier, blurHash, opaque, fit, onDrawn)` is the only
  image composable. Its state lives in the draw phase only: a finished load
  triggers a redraw, never a recomposition. Memory hits draw on the first
  frame, there is a BlurHash placeholder, and the bitmap swaps in immediately.
  Callers clip it themselves.
- `image.MarqueeImages`: `prefetch(urls, opaque)`, `warmDisk(urls)`,
  `cached(url)`, `load(url)` and the suspend `clearCache()`.
- `image.HeroArt`: Home-only backdrops with the scrims composited once on a
  worker thread.

## Shared components (`ui.components`, `ui.library.kit`)

- `PosterCard`, `LandscapeCard`, `PillButton`, `IconCircleButton`, `Chip`,
  `RowHeader`, `SkeletonBlock`, `ProgressBar` and `GlyphIcon`.
- `Modifier.focusCard(...)` draws a crisp ring without scaling.
- The kit provides `InstantList`, `TvField`, `OptionSheet`, `TextSheet`,
  `NetImage` and the screen-state and focus-memory helpers.

Rules for these components:

- no shadows, elevation or blur;
- read binary focus state in draw lambdas;
- give lazy lists stable keys;
- pass lambda colours for text that changes with focus.

## Navigation (`ui.nav`)

- `Route`: `Login`, `Home`, `Library(viewId, title, collectionType)`,
  `Detail(itemId)`, `Person(personId)`, `Search`, `Settings`.
- `LocalNavigator.current` provides `push`, `pop`, `reset`, `home` and
  `open(item)`. `open` sends folders to Library, people to Person and
  everything else to Detail.
- `MarqueeNavHost` handles Back and composes only the top route.
- Playback is started with `ui.nav.Playback.launch(ctx, itemId, startPositionMs)`
  or `Playback.playOrResume(ctx, item)`. `playOrResume` resolves a Series or
  Season to its next-up episode. See [PLAYER_CONTRACT.md](PLAYER_CONTRACT.md).
