package br.said.yunoajudante;

import com.google.gson.*;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Yuno Ajudante — MVP.
 * O Yuno (Muse) manda ordens pela ponte HTTPS (fila no Cloudflare) ou o Said
 * usa /yuno dentro do jogo. O ajudante nasce parado e só trabalha com função.
 * Bloco de construção não sai do nada: consome do inventário/baú ou junta antes.
 */
@Mod(YunoAjudante.MODID)
public final class YunoAjudante {
    public static final String MODID = "yunoajudante";
    private static final Logger LOG = LogUtils.getLogger();
    private static final Gson GSON = new Gson();

    // ---------- estado ----------
    static MinecraftServer server;
    static WanderingTrader helper;
    static final SimpleContainer bag = new SimpleContainer(27);
    static final Deque<Runnable> steps = new ArrayDeque<>();
    static String currentTask = "aguardando função";
    static boolean followMode = false;
    static String currentOrderId = null;
    static final Set<String> doneOrderIds = ConcurrentHashMap.newKeySet();
    static int tickCount = 0;

    // ---------- config da ponte ----------
    static String bridgeUrl = "";
    static String bridgeToken = "";
    static int pollSeconds = 5;
    static ScheduledExecutorService poller;
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public YunoAjudante(FMLJavaModLoadingContext context) {
        RegisterCommandsEvent.BUS.addListener(YunoAjudante::registerCommands);
        TickEvent.ServerTickEvent.Post.BUS.addListener(YunoAjudante::onTick);
        ServerStartedEvent.BUS.addListener(e -> { server = e.getServer(); loadConfig(); startPoller(); });
        ServerStoppingEvent.BUS.addListener(e -> { if (poller != null) poller.shutdownNow(); });
        ServerChatEvent.BUS.addListener(YunoAjudante::onChat);
        LOG.info("[Yuno] Ajudante carregado. Parado, aguardando função.");
    }

    // ================= config =================
    static Path configPath() { return FMLPaths.CONFIGDIR.get().resolve("yuno-ajudante.json"); }
    static void loadConfig() {
        try {
            Path p = configPath();
            if (Files.exists(p)) {
                JsonObject o = JsonParser.parseString(Files.readString(p)).getAsJsonObject();
                if (o.has("bridgeUrl")) bridgeUrl = o.get("bridgeUrl").getAsString();
                if (o.has("bridgeToken")) bridgeToken = o.get("bridgeToken").getAsString();
                if (o.has("pollSeconds")) pollSeconds = Math.max(2, o.get("pollSeconds").getAsInt());
            }
        } catch (Exception e) { LOG.warn("[Yuno] config: {}", e.toString()); }
    }
    static void saveConfig() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("bridgeUrl", bridgeUrl);
            o.addProperty("bridgeToken", bridgeToken);
            o.addProperty("pollSeconds", pollSeconds);
            Files.createDirectories(configPath().getParent());
            Files.writeString(configPath(), GSON.toJson(o));
        } catch (IOException e) { LOG.warn("[Yuno] salvar config: {}", e.toString()); }
    }

    // ================= ponte (polling HTTPS, sem abrir porta) =================
    static void startPoller() {
        if (poller != null) poller.shutdownNow();
        if (bridgeUrl.isBlank() || bridgeToken.isBlank()) { LOG.info("[Yuno] ponte não configurada (/yuno ponte <url> e /yuno token <token>)"); return; }
        poller = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "yuno-ponte"); t.setDaemon(true); return t; });
        poller.scheduleWithFixedDelay(YunoAjudante::pollOnce, 3, pollSeconds, TimeUnit.SECONDS);
        LOG.info("[Yuno] ponte ativa: {}", bridgeUrl);
    }
    static void pollOnce() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(bridgeUrl + "/orders/next"))
                    .header("X-Yuno-Token", bridgeToken).header("X-Yuno-Role", "mod").header("User-Agent", "YunoAjudante/1.0")
                    .timeout(Duration.ofSeconds(15)).GET().build();
            HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200 || res.body() == null || res.body().isBlank()) return;
            JsonObject order = JsonParser.parseString(res.body()).getAsJsonObject();
            if (!order.has("id")) return;
            String id = order.get("id").getAsString();
            if (doneOrderIds.contains(id)) { postResult(id, "duplicada ignorada"); return; }
            if (server != null) server.execute(() -> executeOrder(order));
        } catch (Exception e) { LOG.debug("[Yuno] poll: {}", e.toString()); }
    }
    static void postResult(String id, String result) {
        doneOrderIds.add(id);
        if (bridgeUrl.isBlank()) return;
        CompletableFuture.runAsync(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("result", result);
                body.addProperty("status", statusText());
                HttpRequest req = HttpRequest.newBuilder(URI.create(bridgeUrl + "/orders/" + id + "/result"))
                        .header("X-Yuno-Token", bridgeToken).header("X-Yuno-Role", "mod").header("User-Agent", "YunoAjudante/1.0")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body))).build();
                HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (Exception e) { LOG.debug("[Yuno] resultado: {}", e.toString()); }
        });
    }
    static void sendInbox(String text) { // Said chamando o Yuno de dentro do jogo
        if (bridgeUrl.isBlank() || bridgeToken.isBlank()) return;
        CompletableFuture.runAsync(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("text", text);
                HttpRequest req = HttpRequest.newBuilder(URI.create(bridgeUrl + "/inbox"))
                        .header("X-Yuno-Token", bridgeToken).header("X-Yuno-Role", "mod").header("User-Agent", "YunoAjudante/1.0")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body))).build();
                HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (Exception ignored) {}
        });
    }

    // ================= ordens =================
    static void executeOrder(JsonObject order) {
        String id = order.get("id").getAsString();
        String type = order.has("type") ? order.get("type").getAsString() : "";
        JsonObject p = order.has("params") && order.get("params").isJsonObject()
                ? order.getAsJsonObject("params") : new JsonObject();
        currentOrderId = id;
        try {
            String r = dispatch(type, p);
            say("Ordem recebida: " + type + " — " + r);
            if (steps.isEmpty()) { postResult(id, r); currentOrderId = null; }
            // se há passos na fila, o resultado vai quando a fila esvaziar (onTick)
        } catch (Exception e) {
            postResult(id, "erro: " + e.getMessage());
            currentOrderId = null;
        }
    }

    static String dispatch(String type, JsonObject p) {
        ServerPlayer player = firstPlayer();
        switch (type) {
            case "status": return statusText();
            case "say": say(str(p, "text", "")); return "falei no chat";
            case "come": case "follow": followMode = type.equals("follow"); ensureHelper(player); teleportHelperToPlayer(player); currentTask = followMode ? "seguindo o Said" : "aguardando função"; return followMode ? "seguindo" : "vim até você";
            case "stop": steps.clear(); followMode = false; currentTask = "aguardando função"; return "parei";
            case "build": return taskBuild(player, str(p, "blueprint", ""), bool(p, "gather", true));
            case "mine": return taskMine(player, str(p, "block", ""), num(p, "radius", 4), num(p, "depth", 3));
            case "chop": return taskChop(player, num(p, "count", 1));
            case "hunt": return taskHunt(player, str(p, "mob", ""), num(p, "count", 1));
            case "deposit": return taskDeposit(player);
            case "collect": collectDrops(player); return "coletei os drops perto";
            default: return "ordem desconhecida: " + type;
        }
    }
    static String str(JsonObject o, String k, String d) { return o.has(k) ? o.get(k).getAsString() : d; }
    static int num(JsonObject o, String k, int d) { return o.has(k) ? o.get(k).getAsInt() : d; }
    static boolean bool(JsonObject o, String k, boolean d) { return o.has(k) ? o.get(k).getAsBoolean() : d; }

    // ================= ajudante =================
    static ServerPlayer firstPlayer() {
        if (server == null || server.getPlayerList().getPlayers().isEmpty()) return null;
        return server.getPlayerList().getPlayers().get(0);
    }
    static ServerLevel levelOf(ServerPlayer p) { return p != null ? (ServerLevel) p.level() : server.overworld(); }

    static WanderingTrader ensureHelper(ServerPlayer player) {
        if (helper != null && helper.isAlive()) return helper;
        ServerLevel level = levelOf(player);
        // procura um ajudante já existente no mundo
        for (Entity e : level.getAllEntities()) {
            if (e instanceof WanderingTrader wt && wt.getCustomName() != null
                    && wt.getCustomName().getString().equals("Yuno")) { helper = wt; return helper; }
        }
        BlockPos at = player != null ? player.blockPosition().offset(2, 0, 0) : new BlockPos(0, 80, 0);
        helper = EntityType.WANDERING_TRADER.create(level, null, at, net.minecraft.world.entity.EntitySpawnReason.COMMAND, false, false);
        if (helper == null) return null;
        helper.setCustomName(Component.literal("Yuno"));
        helper.setCustomNameVisible(true);
        helper.setInvulnerable(true);
        helper.setPersistenceRequired();
        helper.setNoAi(true); // parado até receber função; movimento é nosso, passo a passo
        level.addFreshEntity(helper);
        say("Cheguei. Parado, aguardando função.");
        return helper;
    }
    static void teleportHelperToPlayer(ServerPlayer player) {
        if (player == null || ensureHelper(player) == null) return;
        helper.teleportTo(player.getX() + 1.5, player.getY(), player.getZ() + 1.5);
    }
    static void say(String msg) {
        if (server != null) server.getPlayerList().broadcastSystemMessage(Component.literal("[Yuno] " + msg), false);
        LOG.info("[Yuno] {}", msg);
    }
    static String statusText() {
        ServerPlayer p = firstPlayer();
        String pos = helper != null ? String.format("%.0f,%.0f,%.0f", helper.getX(), helper.getY(), helper.getZ()) : "sem ajudante no mundo";
        int items = 0; StringBuilder inv = new StringBuilder();
        for (int i = 0; i < bag.getContainerSize(); i++) {
            ItemStack s = bag.getItem(i);
            if (!s.isEmpty()) { items += s.getCount(); inv.append(s.getCount()).append("x ").append(BuiltInRegistries.ITEM.getKey(s.getItem()).getPath()).append("; "); }
        }
        return "tarefa=" + currentTask + " | posição=" + pos + " | mochila=" + items + " itens"
                + (inv.length() > 0 ? " (" + inv + ")" : "")
                + (p != null ? " | Said em " + p.blockPosition().toShortString() : "");
    }

    // ================= tick / fila de passos =================
    static void onTick(TickEvent.ServerTickEvent.Post event) {
        tickCount++;
        ServerPlayer player = firstPlayer();
        if (followMode && player != null && helper != null && tickCount % 20 == 0) {
            if (helper.distanceTo(player) > 6) teleportHelperToPlayer(player);
        }
        if (tickCount % 4 != 0) return; // ~5 passos por segundo: leve no celular
        Runnable step = steps.poll();
        if (step != null) {
            try { step.run(); } catch (Exception e) { LOG.warn("[Yuno] passo: {}", e.toString()); }
            if (steps.isEmpty()) {
                currentTask = followMode ? "seguindo o Said" : "aguardando função";
                say("Pronto. " + statusText());
                if (currentOrderId != null) { postResult(currentOrderId, "concluído. " + statusText()); currentOrderId = null; }
            }
        }
    }
    static void enqueue(String task, List<Runnable> list) {
        currentTask = task;
        steps.addAll(list);
    }

    // ================= inventário / material (bloco não sai do nada) =================
    static int countAvailable(ServerPlayer player, Item item) {
        int n = 0;
        for (int i = 0; i < bag.getContainerSize(); i++) { ItemStack s = bag.getItem(i); if (s.is(item)) n += s.getCount(); }
        if (player != null) for (ItemStack s : player.getInventory().items) if (s.is(item)) n += s.getCount();
        ChestBlockEntity chest = nearestChest(player, 10);
        if (chest != null) for (int i = 0; i < chest.getContainerSize(); i++) { ItemStack s = chest.getItem(i); if (s.is(item)) n += s.getCount(); }
        return n;
    }
    static boolean consume(ServerPlayer player, Item item) {
        for (int i = 0; i < bag.getContainerSize(); i++) { ItemStack s = bag.getItem(i); if (s.is(item)) { s.shrink(1); return true; } }
        ChestBlockEntity chest = nearestChest(player, 10);
        if (chest != null) for (int i = 0; i < chest.getContainerSize(); i++) { ItemStack s = chest.getItem(i); if (s.is(item)) { s.shrink(1); chest.setChanged(); return true; } }
        if (player != null) for (ItemStack s : player.getInventory().items) if (s.is(item)) { s.shrink(1); return true; }
        return false;
    }
    static void addToBag(ItemStack stack) {
        ItemStack rest = bag.addItem(stack.copy());
        if (!rest.isEmpty() && helper != null) helper.spawnAtLocation((ServerLevel) helper.level(), rest);
    }
    static ChestBlockEntity nearestChest(ServerPlayer player, int radius) {
        if (player == null) return null;
        ServerLevel level = levelOf(player);
        BlockPos c = helper != null ? helper.blockPosition() : player.blockPosition();
        ChestBlockEntity best = null; double bd = 1e9;
        for (BlockPos pos : BlockPos.betweenClosed(c.offset(-radius, -3, -radius), c.offset(radius, 3, radius))) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof ChestBlockEntity chest) {
                double d = pos.distSqr(c);
                if (d < bd) { bd = d; best = chest; }
            }
        }
        return best;
    }
    static void collectDrops(ServerPlayer player) {
        if (ensureHelper(player) == null) return;
        ServerLevel level = levelOf(player);
        for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, helper.getBoundingBox().inflate(10))) {
            addToBag(ie.getItem());
            ie.discard();
        }
    }

    // ================= tarefas =================
    static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("tabua", "oak_planks"), Map.entry("tronco", "oak_log"), Map.entry("madeira", "oak_log"),
            Map.entry("pedra", "stone"), Map.entry("pedregulho", "cobblestone"), Map.entry("vidro", "glass"),
            Map.entry("tijolo", "bricks"), Map.entry("terra", "dirt"), Map.entry("areia", "sand"),
            Map.entry("cascalho", "gravel"), Map.entry("cerca", "oak_fence"));

    record Placement(BlockPos pos, Block block) {}

    static String taskBuild(ServerPlayer player, String blueprint, boolean gather) {
        if (player == null) return "sem jogador no mundo";
        ensureHelper(player);
        List<Placement> plan;
        try { plan = parseBlueprint(blueprint, player); }
        catch (IllegalArgumentException e) { return "projeto inválido: " + e.getMessage(); }
        Map<Item, Integer> need = new HashMap<>();
        for (Placement pl : plan) need.merge(pl.block().asItem(), 1, Integer::sum);
        List<Runnable> list = new ArrayList<>();
        // juntar material que falta (madeira/pedra/terra perto) antes de construir
        for (Map.Entry<Item, Integer> e : need.entrySet()) {
            int missing = e.getValue() - countAvailable(player, e.getKey());
            if (missing > 0 && gather) {
                int m = missing; Item item = e.getKey();
                list.add(() -> gatherMaterial(player, item, m));
            }
        }
        list.add(() -> {
            StringBuilder falta = new StringBuilder();
            for (Map.Entry<Item, Integer> e : need.entrySet()) {
                int missing = e.getValue() - countAvailable(player, e.getKey());
                if (missing > 0) falta.append(missing).append("x ").append(BuiltInRegistries.ITEM.getKey(e.getKey()).getPath()).append("; ");
            }
            if (falta.length() > 0) { steps.clear(); say("Falta material, não vou tirar do nada: " + falta + "Coloca no baú e pede de novo."); }
        });
        ServerLevel level = levelOf(player);
        for (Placement pl : plan) {
            list.add(() -> {
                if (helper != null) helper.teleportTo(pl.pos().getX() + 0.5, pl.pos().getY() + 1, pl.pos().getZ() + 0.5);
                if (consume(player, pl.block().asItem())) {
                    level.setBlock(pl.pos(), pl.block().defaultBlockState(), 3);
                }
            });
        }
        enqueue("construindo (" + plan.size() + " blocos)", list);
        return "construindo " + plan.size() + " blocos, juntando material antes se faltar";
    }

    static List<Placement> parseBlueprint(String code, ServerPlayer player) {
        // Formato YUNO1 (mesmo do addon Bedrock):
        // YUNO1; nome=Casinha; T=oak_planks,P=cobblestone; camada0: PPP/ P P/PPP; camada1: ...
        String[] parts = code.split(";");
        if (parts.length < 3 || !parts[0].trim().equals("YUNO1")) throw new IllegalArgumentException("comece com YUNO1;");
        Map<Character, Block> legend = new HashMap<>();
        List<List<String>> layers = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.startsWith("nome=") || part.isEmpty()) continue;
            if (part.startsWith("camada")) {
                String rows = part.substring(part.indexOf(':') + 1).trim();
                layers.add(Arrays.asList(rows.split("/")));
            } else {
                for (String kv : part.split(",")) {
                    String[] e = kv.trim().split("=");
                    if (e.length != 2 || e[0].trim().length() != 1) throw new IllegalArgumentException("legenda: " + kv);
                    String name = ALIASES.getOrDefault(e[1].trim().toLowerCase(), e[1].trim());
                    Block b = BuiltInRegistries.BLOCK.get(ResourceLocation.withDefaultNamespace(name))
                            .map(h -> h.value()).orElse(Blocks.AIR);
                    if (b == Blocks.AIR) throw new IllegalArgumentException("bloco desconhecido: " + name);
                    legend.put(e[0].trim().charAt(0), b);
                }
            }
        }
        if (layers.isEmpty()) throw new IllegalArgumentException("sem camadas");
        // origem: 3 blocos à frente do jogador, direção que ele olha
        var dir = player.getDirection();
        BlockPos origin = player.blockPosition().relative(dir, 3);
        List<Placement> out = new ArrayList<>();
        for (int y = 0; y < layers.size(); y++) {
            List<String> rows = layers.get(y);
            for (int r = 0; r < rows.size(); r++) {
                String row = rows.get(r);
                for (int c = 0; c < row.length(); c++) {
                    char ch = row.charAt(c);
                    if (ch == '.' || ch == ' ') continue;
                    Block b = legend.get(ch);
                    if (b == null) throw new IllegalArgumentException("letra sem legenda: " + ch);
                    // linha = frente->trás, coluna = esquerda->direita, girando com o jogador
                    BlockPos pos = origin.relative(dir, r).relative(dir.getClockWise(), c).above(y);
                    out.add(new Placement(pos, b));
                    if (out.size() > 1024) throw new IllegalArgumentException("projeto grande demais (máx 1024 blocos)");
                }
            }
        }
        return out;
    }

    static void gatherMaterial(ServerPlayer player, Item item, int missing) {
        ServerLevel level = levelOf(player);
        BlockPos c = player.blockPosition();
        int got = 0;
        // madeira: troncos perto; pedra/pedregulho: pedra; terra/areia/cascalho: o próprio
        for (BlockPos pos : BlockPos.betweenClosed(c.offset(-16, -4, -16), c.offset(16, 12, 16))) {
            if (got >= missing) break;
            BlockState st = level.getBlockState(pos);
            boolean match = false;
            String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
            if (item == Items.OAK_PLANKS || item == Items.OAK_LOG) match = id.endsWith("_log");
            else if (item == Items.COBBLESTONE || item == Items.STONE) match = st.is(Blocks.STONE) || st.is(Blocks.COBBLESTONE);
            else match = st.getBlock().asItem() == item;
            if (match) {
                level.destroyBlock(pos, false);
                got += (item == Items.OAK_PLANKS) ? 4 : 1;
                addToBag(new ItemStack(item, item == Items.OAK_PLANKS ? 4 : 1));
            }
        }
        say("Juntei material: " + Math.min(got, missing) + "/" + missing + " " + BuiltInRegistries.ITEM.getKey(item).getPath());
    }

    static int pickaxeTier(ServerPlayer player) {
        int best = 0;
        List<ItemStack> all = new ArrayList<>();
        for (int i = 0; i < bag.getContainerSize(); i++) all.add(bag.getItem(i));
        if (player != null) all.addAll(player.getInventory().items);
        for (ItemStack s : all) {
            String id = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
            if (!id.endsWith("_pickaxe")) continue;
            int t = id.startsWith("wooden") ? 1 : id.startsWith("stone") ? 2 : id.startsWith("iron") ? 3
                    : id.startsWith("golden") ? 2 : id.startsWith("diamond") ? 4 : id.startsWith("netherite") ? 5 : 0;
            best = Math.max(best, t);
        }
        return best;
    }
    static int oreTier(String id) {
        if (id.contains("coal")) return 1;
        if (id.contains("iron") || id.contains("copper") || id.contains("lapis")) return 2;
        if (id.contains("gold") || id.contains("redstone") || id.contains("diamond") || id.contains("emerald")) return 3;
        if (id.contains("ancient_debris")) return 4;
        return 0;
    }

    static String taskMine(ServerPlayer player, String blockName, int radius, int depth) {
        if (player == null) return "sem jogador";
        ensureHelper(player);
        ServerLevel level = levelOf(player);
        BlockPos c = player.blockPosition();
        String target = ALIASES.getOrDefault(blockName.toLowerCase(), blockName.toLowerCase());
        List<BlockPos> targets = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(c.offset(-radius, -depth, -radius), c.offset(radius, 2, radius))) {
            BlockState st = level.getBlockState(pos);
            String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
            boolean match = target.isBlank() ? id.endsWith("_ore") || id.equals("ancient_debris") : id.contains(target);
            if (match && !st.isAir()) targets.add(pos.immutable());
        }
        if (targets.isEmpty()) return "não achei " + (target.isBlank() ? "minério" : target) + " perto";
        int tier = pickaxeTier(player);
        List<Runnable> list = new ArrayList<>();
        for (BlockPos pos : targets) {
            list.add(() -> {
                BlockState st = level.getBlockState(pos);
                String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                if (oreTier(id) > tier) { say("Preciso de picareta melhor para " + id + " (nível " + oreTier(id) + ")"); return; }
                if (helper != null) helper.teleportTo(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
                level.destroyBlock(pos, true, helper);
                collectDrops(player);
            });
        }
        enqueue("minerando " + targets.size() + " blocos", list);
        return "minerando " + targets.size() + " blocos";
    }

    static String taskChop(ServerPlayer player, int count) {
        if (player == null) return "sem jogador";
        ensureHelper(player);
        ServerLevel level = levelOf(player);
        BlockPos c = player.blockPosition();
        // acha troncos base de árvores perto e derruba a árvore inteira (conectados)
        Set<BlockPos> all = new LinkedHashSet<>();
        int trees = 0;
        outer:
        for (BlockPos pos : BlockPos.betweenClosed(c.offset(-16, -2, -16), c.offset(16, 6, 16))) {
            if (trees >= count) break;
            if (!BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath().endsWith("_log")) continue;
            if (all.contains(pos)) continue;
            // BFS da árvore
            Deque<BlockPos> q = new ArrayDeque<>(); Set<BlockPos> tree = new HashSet<>();
            q.add(pos.immutable());
            while (!q.isEmpty() && tree.size() < 128) {
                BlockPos cur = q.poll();
                if (!tree.add(cur)) continue;
                for (BlockPos n : BlockPos.betweenClosed(cur.offset(-1, -1, -1), cur.offset(1, 1, 1))) {
                    if (BuiltInRegistries.BLOCK.getKey(level.getBlockState(n).getBlock()).getPath().endsWith("_log")
                            && !tree.contains(n) && Math.abs(n.getX() - pos.getX()) <= 6 && Math.abs(n.getZ() - pos.getZ()) <= 6)
                        q.add(n.immutable());
                }
            }
            if (tree.size() >= 3) { all.addAll(tree); trees++; if (trees >= count) break outer; }
        }
        if (all.isEmpty()) return "não achei árvore perto";
        List<BlockPos> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparingInt(BlockPos::getY).reversed());
        List<Runnable> list = new ArrayList<>();
        for (BlockPos pos : sorted) list.add(() -> {
            if (helper != null) helper.teleportTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            level.destroyBlock(pos, true, helper);
            collectDrops(player);
        });
        enqueue("derrubando " + trees + " árvore(s), " + sorted.size() + " troncos", list);
        return "derrubando " + trees + " árvore(s) inteira(s): " + sorted.size() + " troncos";
    }

    static final Map<String, String> MOBS = Map.ofEntries(
            Map.entry("blaze", "blaze"), Map.entry("enderman", "enderman"), Map.entry("zumbi", "zombie"),
            Map.entry("esqueleto", "skeleton"), Map.entry("creeper", "creeper"), Map.entry("aranha", "spider"),
            Map.entry("bruxa", "witch"), Map.entry("slime", "slime"), Map.entry("piglin", "piglin"),
            Map.entry("vaca", "cow"), Map.entry("porco", "pig"), Map.entry("galinha", "chicken"),
            Map.entry("ovelha", "sheep"), Map.entry("cavalo", "horse"), Map.entry("lobo", "wolf"));

    static String taskHunt(ServerPlayer player, String mobName, int count) {
        if (player == null) return "sem jogador";
        ensureHelper(player);
        ServerLevel level = levelOf(player);
        String id = MOBS.getOrDefault(mobName.toLowerCase(), mobName.toLowerCase());
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.withDefaultNamespace(id))
                .map(h -> h.value()).orElse(null);
        if (type == null) return "mob desconhecido: " + mobName;
        List<Runnable> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(() -> {
                Mob target = null; double bd = 1e9;
                for (Entity e : level.getAllEntities()) {
                    if (e.getType() == type && e instanceof Mob m && m.isAlive()) {
                        double d = m.distanceToSqr(player);
                        if (d < bd && d < 64 * 64) { bd = d; target = m; }
                    }
                }
                if (target == null) { say("Não achei " + id + " por perto."); return; }
                // bate até matar (dano conforme espada na mochila/inventário)
                float dmg = 6f;
                for (int s = 0; s < bag.getContainerSize(); s++) {
                    String iid = BuiltInRegistries.ITEM.getKey(bag.getItem(s).getItem()).getPath();
                    if (iid.endsWith("_sword")) dmg = Math.max(dmg, iid.startsWith("netherite") ? 11 : iid.startsWith("diamond") ? 10 : iid.startsWith("iron") ? 9 : 7);
                }
                int guard = 0;
                while (target.isAlive() && guard++ < 40) {
                    helper.teleportTo(target.getX(), target.getY(), target.getZ());
                    target.hurtServer(level, level.damageSources().mobAttack(helper), dmg);
                }
                collectDrops(player);
                say("Cacei " + id + " e coletei os drops.");
            });
        }
        list.add(() -> taskDeposit(player));
        enqueue("caçando " + count + "x " + id, list);
        return "caçando " + count + "x " + id;
    }

    static String taskDeposit(ServerPlayer player) {
        ChestBlockEntity chest = nearestChest(player, 16);
        if (chest == null) return "não achei baú perto para guardar";
        if (helper != null) helper.teleportTo(chest.getBlockPos().getX() + 0.5, chest.getBlockPos().getY() + 1, chest.getBlockPos().getZ() + 0.5);
        int moved = 0;
        for (int i = 0; i < bag.getContainerSize(); i++) {
            ItemStack s = bag.getItem(i);
            if (s.isEmpty()) continue;
            ItemStack rest = s.copy();
            for (int j = 0; j < chest.getContainerSize() && !rest.isEmpty(); j++) {
                ItemStack in = chest.getItem(j);
                if (in.isEmpty()) { chest.setItem(j, rest.copy()); moved += rest.getCount(); rest = ItemStack.EMPTY; }
                else if (ItemStack.isSameItemSameComponents(in, rest) && in.getCount() < in.getMaxStackSize()) {
                    int add = Math.min(rest.getCount(), in.getMaxStackSize() - in.getCount());
                    in.grow(add); rest.shrink(add); moved += add;
                }
            }
            bag.setItem(i, rest);
        }
        chest.setChanged();
        return "guardei " + moved + " itens no baú";
    }

    // ================= chat / comandos =================
    static void onChat(ServerChatEvent event) {
        String msg = event.getRawText();
        if (msg.toLowerCase().startsWith("yuno") || msg.toLowerCase().contains("yuno,")) {
            sendInbox(event.getPlayer().getName().getString() + ": " + msg);
            say("Ouvi. Já mandei pro Yuno de verdade responder/agir.");
        }
    }

    static void registerCommands(RegisterCommandsEvent event) {
        var d = event.getDispatcher();
        d.register(Commands.literal("yuno")
                .then(Commands.literal("status").executes(c -> reply(c.getSource(), statusText())))
                .then(Commands.literal("vem").executes(c -> reply(c.getSource(), dispatch("come", new JsonObject()))))
                .then(Commands.literal("segue").executes(c -> reply(c.getSource(), dispatch("follow", new JsonObject()))))
                .then(Commands.literal("para").executes(c -> reply(c.getSource(), dispatch("stop", new JsonObject()))))
                .then(Commands.literal("guardar").executes(c -> reply(c.getSource(), dispatch("deposit", new JsonObject()))))
                .then(Commands.literal("coletar").executes(c -> reply(c.getSource(), dispatch("collect", new JsonObject()))))
                .then(Commands.literal("minerar").then(Commands.argument("bloco", StringArgumentType.word())
                        .executes(c -> { JsonObject p = new JsonObject(); p.addProperty("block", StringArgumentType.getString(c, "bloco")); return reply(c.getSource(), dispatch("mine", p)); })))
                .then(Commands.literal("arvore").executes(c -> reply(c.getSource(), dispatch("chop", new JsonObject()))))
                .then(Commands.literal("cacar").then(Commands.argument("mob", StringArgumentType.word())
                        .then(Commands.argument("qtd", IntegerArgumentType.integer(1, 20))
                                .executes(c -> { JsonObject p = new JsonObject(); p.addProperty("mob", StringArgumentType.getString(c, "mob")); p.addProperty("count", IntegerArgumentType.getInteger(c, "qtd")); return reply(c.getSource(), dispatch("hunt", p)); }))))
                .then(Commands.literal("construir").then(Commands.argument("codigo", StringArgumentType.greedyString())
                        .executes(c -> { JsonObject p = new JsonObject(); p.addProperty("blueprint", StringArgumentType.getString(c, "codigo")); return reply(c.getSource(), dispatch("build", p)); })))
                .then(Commands.literal("pedir").then(Commands.argument("texto", StringArgumentType.greedyString())
                        .executes(c -> { sendInbox(StringArgumentType.getString(c, "texto")); return reply(c.getSource(), "pedido enviado pro Yuno"); })))
                .then(Commands.literal("ponte").then(Commands.argument("url", StringArgumentType.greedyString())
                        .executes(c -> { bridgeUrl = StringArgumentType.getString(c, "url").replaceAll("/$", ""); saveConfig(); startPoller(); return reply(c.getSource(), "ponte configurada"); })))
                .then(Commands.literal("token").then(Commands.argument("token", StringArgumentType.greedyString())
                        .executes(c -> { bridgeToken = StringArgumentType.getString(c, "token").trim(); saveConfig(); startPoller(); return reply(c.getSource(), "token salvo (só neste aparelho)"); })))
        );
    }
    static int reply(CommandSourceStack src, String msg) {
        src.sendSystemMessage(Component.literal("[Yuno] " + msg));
        return 1;
    }
}
