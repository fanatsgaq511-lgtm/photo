package ru.fanat.skyops;

import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.event.Listener;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * SkyOps - purely in-game Minecraft drone simulation.
 * Most Bukkit calls are reflection-based to avoid linking against stale local
 * API stubs and to tolerate small CraftBukkit/Paper implementation differences.
 */
public final class SkyOps extends JavaPlugin implements CommandExecutor, Listener {
    private static final String PLAYER_API = "org.bukkit.entity.Player";
    private static final String ENTITY_API = "org.bukkit.entity.Entity";
    private static final String WORLD_API = "org.bukkit.World";
    private static final String LOCATION_API = "org.bukkit.Location";
    private static final String CONFIG_API = "org.bukkit.configuration.ConfigurationSection";

    private final Map<Integer, Drone> drones = new HashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Set<Object> blockTasks = new HashSet<>();
    private final Set<Object> effectTasks = new HashSet<>();
    private final Set<String> warnedSounds = new HashSet<>();

    private Object tickTask;
    private int nextDroneId = 1;

    private double fpvSpeed;
    private double shahedSpeed;
    private double shahedManualFlySpeed;
    private double shahedTurnDegreesPerTick;
        private int observerViewDistanceChunks;
    private double observerCameraDistance;
    private double freeModeSpeedMultiplier;
    private ControlMode fpvDefaultControlMode;
    private ControlMode shahedDefaultControlMode;
    private double fpvPower;
    private double shahedPower;
    private double fpvRange;
    private double shahedRange;
    private int fpvBlockRadius;
    private int shahedBlockRadius;
    private int maxActiveDrones;
    private int cooldownSeconds;
    private int blocksPerTick;
    private boolean damage;
    private boolean destroyBlocks;
    private boolean particles;
    private boolean sounds;
    private boolean flightSounds;
    private boolean modelsEnabled;
    private boolean fuseOnImpact;
    private float flightSoundVolume;
    private int flightSoundIntervalTicks;
    // --- tuning.yml ---
    private static final String TUNING_FILE = "tuning.yml";
    private int shahedUpdateIntervalTicks = 1;
    private int modelUpdateIntervalTicks = 1;
    private boolean displayModels = true;
    private int displayTeleportDuration = -1;
    private double displayBlockScale = 0.98;
    private double displayViewRange = 2.0;
    private boolean displayRotateBlocks = true;
    private boolean detailedModels = true;
    private String shahedEngineMaterial = "POLISHED_BLACKSTONE";
    private String shahedPropMaterial = "BLACK_CONCRETE";
    private String fpvLensMaterial = "CYAN_STAINED_GLASS";
    private static final int TUNING_VERSION = 2;
    private double dopplerStrength = 1.0;
    private double flightSoundRange = 64.0;
    private boolean layeredSounds = true;
    private String fpvEngineSound = "minecraft:entity.bee.loop";
    private float fpvEnginePitch = 1.9f;
    private String shahedEngineSound = "minecraft:entity.bee.loop_aggressive";
    private float shahedEnginePitch = 0.55f;
    private double explosionQuality = 1.0;
    private Method particleAreaMethod;
    private Method particleDataMethod;
    private String fpvBodyMaterial;
    private String fpvDetailMaterial;
    private String fpvRotorMaterial;
    private String shahedBodyMaterial;
    private String shahedNoseMaterial;
    private String shahedWingMaterial;

    @Override
    public void onEnable() {
        try {
            invokeJavaPlugin("saveDefaultConfig");
            loadSettings();
            registerCommand("skyops");
            registerEvents();
            tickTask = scheduleRepeating(this::tick, 1L, 1L);
            log("SkyOps 1.0.7 включён. Shahed: каждые " + shahedUpdateIntervalTicks + " т., модели: каждые " + modelUpdateIntervalTicks + " т., сущность модели: " + (displayModels ? "BLOCK_DISPLAY" : "FALLING_BLOCK") + " (tuning.yml). Команда: /skyops help");
        } catch (Throwable error) {
            logError("Не удалось запустить SkyOps", error);
            throw new IllegalStateException("SkyOps startup failed", error);
        }
    }

    @Override
    public void onDisable() {
        try {
            cancelTask(tickTask);
            tickTask = null;
            for (Object task : new ArrayList<>(blockTasks)) cancelTask(task);
            blockTasks.clear();
            for (Object task : new ArrayList<>(effectTasks)) cancelTask(task);
            effectTasks.clear();

            for (Session session : new ArrayList<>(sessions.values())) {
                try {
                    restoreSession(session, false);
                } catch (Throwable error) {
                    logError("Не удалось восстановить игрока при выключении", error);
                }
            }
            sessions.clear();

            for (Drone drone : new ArrayList<>(drones.values())) removeModel(drone);
            drones.clear();
        } catch (Throwable error) {
            logError("Ошибка при выключении SkyOps", error);
        }
    }

    private void registerCommand(String name) throws Exception {
        Object pluginCommand = JavaPlugin.class.getMethod("getCommand", String.class).invoke(this, name);
        if (pluginCommand == null) throw new IllegalStateException("Команда /" + name + " отсутствует в plugin.yml");
        Class<?> commandClass = Class.forName("org.bukkit.command.PluginCommand");
        commandClass.getMethod("setExecutor", CommandExecutor.class).invoke(pluginCommand, this);
    }

    private void registerEvents() throws Exception {
        Object manager = classFor("org.bukkit.Bukkit").getMethod("getPluginManager").invoke(null);
        classFor("org.bukkit.plugin.PluginManager")
                .getMethod("registerEvents", Listener.class, classFor("org.bukkit.plugin.Plugin"))
                .invoke(manager, this, this);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        try {
            Object player = call("org.bukkit.event.player.PlayerQuitEvent", event, "getPlayer");
            UUID id = uuid(player);
            Session session = sessions.remove(id);
            if (session == null) return;
            Drone drone = drones.get(session.droneId);
            if (session.pilot && drone != null && id.equals(drone.pilot)) {
                drone.pilot = null;
                drone.previousLocation = cloneLocation(drone.location);
            }
            restoreSession(session, player, false);
        } catch (Throwable error) {
            logError("Не удалось вернуть режим игрока при выходе", error);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
                sendHelp(sender);
                return true;
            }

            String sub = args[0].toLowerCase(Locale.ROOT);
            switch (sub) {
                case "fpv" -> launchFpv(sender);
                case "shahed" -> launchShahed(sender, args);
                case "observe", "watch" -> observe(sender, args);
                case "viewdistance" -> setObserverViewDistance(sender, args);
                case "observerdistance", "observedistance" -> setObserverCameraDistance(sender, args);
                case "control", "takeover" -> control(sender, args);
                case "mode" -> setControlMode(sender, args);
                case "return", "exit" -> returnFromSession(sender);
                case "detonate", "boom" -> detonateCommand(sender, args);
                case "cancel", "remove" -> cancelCommand(sender, args);
                case "list" -> listDrones(sender);
                case "status" -> status(sender);
                case "settings", "config" -> settings(sender);
                case "speed" -> setNumeric(sender, args, "speed");
                case "manualspeed" -> setNumeric(sender, args, "manualspeed");
                case "power" -> setNumeric(sender, args, "power");
                case "range" -> setNumeric(sender, args, "range");
                case "blockradius" -> setNumeric(sender, args, "blockradius");
                case "blocks" -> setToggle(sender, args, "blocks");
                case "damage" -> setToggle(sender, args, "damage");
                case "effects" -> setToggle(sender, args, "effects");
                case "sounds" -> setToggle(sender, args, "sounds");
                case "flightsounds" -> setToggle(sender, args, "flightsounds");
                case "models" -> setToggle(sender, args, "models");
                case "flightvolume" -> setFlightVolume(sender, args);
                case "fuse" -> setToggle(sender, args, "fuse");
                case "maxactive" -> setMaxActive(sender, args);
                case "reload" -> reloadSettings(sender);
                default -> {
                    message(sender, "&cНеизвестная команда. Используй &e/skyops help&c.");
                    sendHelp(sender);
                }
            }
        } catch (Throwable error) {
            logError("Ошибка команды /skyops", error);
            message(sender, "&cКоманда завершилась с ошибкой. Подробности записаны в консоль.");
        }
        return true;
    }

    // ---------------------------------------------------------------------
    // Launching and sessions
    // ---------------------------------------------------------------------

    private void launchFpv(CommandSender sender) throws Exception {
        if (!requireUse(sender)) return;
        Object player = requirePlayer(sender);
        if (player == null) return;
        if (!canLaunch(sender, player)) return;

        Object eye = call(PLAYER_API, player, "getEyeLocation");
        Object world = call(LOCATION_API, eye, "getWorld");
        Drone drone = new Drone(nextDroneId++, DroneType.FPV, uuid(player), world);
        drone.controlMode = fpvDefaultControlMode;
        drone.origin = cloneLocation(eye);
        drone.location = cloneLocation(eye);
        drone.previousLocation = cloneLocation(eye);
        drone.lastYaw = number(eye, "getYaw").floatValue();
        drone.lastPitch = number(eye, "getPitch").floatValue();

        if (!spawnModel(drone, "§bFPV #" + drone.id)) {
            message(sender, "&cНе удалось создать модель FPV-дрона. Проверь доступность FallingBlock и материалов модели на сервере.");
            return;
        }

        drones.put(drone.id, drone);
        cooldowns.put(uuid(player), System.currentTimeMillis());
        enterPilotSession(player, drone, false);
        notifyOwner(drone, "&aFPV-дрон &f#" + drone.id + " &aзапущен. Управление: WASD, пробел, Shift. Выход: /skyops return");
        launchEffects(drone);
    }

    private void launchShahed(CommandSender sender, String[] args) throws Exception {
        if (!requireUse(sender)) return;
        Object player = requirePlayer(sender);
        if (player == null) return;
        if (args.length != 2 && args.length != 4) {
            message(sender, "&eИспользование: /skyops shahed <игрок> &7или &e/skyops shahed <x> <y> <z>");
            return;
        }
        if (!canLaunch(sender, player)) return;

        Object world = call(PLAYER_API, player, "getWorld");
        Object targetLocation;
        if (args.length == 2) {
            Object selectedPlayer = getPlayerExact(args[1]);
            if (selectedPlayer == null) {
                message(sender, "&cИгрок не найден или не в сети: &f" + args[1]);
                return;
            }
            Object targetWorld = call(PLAYER_API, selectedPlayer, "getWorld");
            if (!sameWorld(world, targetWorld)) {
                message(sender, "&cЦель должна находиться в том же мире.");
                return;
            }
            // Lock the target to the player's coordinates at launch time. The Shahed
            // follows a coordinate, not a live player entity, so the route stays stable.
            targetLocation = cloneLocation(call(PLAYER_API, selectedPlayer, "getLocation"));
        } else {
            Double x = parseDouble(args[1]);
            Double y = parseDouble(args[2]);
            Double z = parseDouble(args[3]);
            if (x == null || y == null || z == null) {
                message(sender, "&cКоординаты должны быть числами.");
                return;
            }
            targetLocation = newLocation(world, x, y, z, 0f, 0f);
        }

        Object eye = call(PLAYER_API, player, "getEyeLocation");
        double[] direction = directionFromLocation(eye);
        Object start = offsetLocation(eye, direction[0] * 1.8, direction[1] * 1.8, direction[2] * 1.8);
        Drone drone = new Drone(nextDroneId++, DroneType.SHAHED, uuid(player), world);
        drone.origin = cloneLocation(start);
        drone.location = cloneLocation(start);
        drone.previousLocation = cloneLocation(start);
        drone.lastYaw = number(eye, "getYaw").floatValue();
        drone.lastPitch = number(eye, "getPitch").floatValue();
        drone.targetLocation = cloneLocation(targetLocation);
        drone.controlMode = shahedDefaultControlMode;
        drone.speed = shahedSpeed;

        if (!spawnModel(drone, "§6Shahed #" + drone.id)) {
            message(sender, "&cНе удалось создать модель Shahed. Проверь поддержку FallingBlock и материалов модели на сервере.");
            return;
        }
        drones.put(drone.id, drone);
        cooldowns.put(uuid(player), System.currentTimeMillis());
        notifyOwner(drone, "&6Shahed &f#" + drone.id + " &6запущен по координатам: &f" + describeTarget(drone));
        launchEffects(drone);
    }

    private boolean canLaunch(CommandSender sender, Object player) throws Exception {
        if (sessions.containsKey(uuid(player))) {
            message(sender, "&cСначала выйди из текущего режима: /skyops return");
            return false;
        }
        if (drones.size() >= maxActiveDrones && !hasPermission(sender, "skyops.admin")) {
            message(sender, "&cДостигнут лимит активных дронов: " + maxActiveDrones);
            return false;
        }
        long last = cooldowns.getOrDefault(uuid(player), 0L);
        long remaining = cooldownSeconds * 1000L - (System.currentTimeMillis() - last);
        if (remaining > 0) {
            message(sender, "&cПодожди ещё " + ((remaining + 999) / 1000) + " сек. перед следующим запуском.");
            return false;
        }
        return true;
    }

    private void enterPilotSession(Object player, Drone drone, boolean existing) throws Exception {
        Session session = captureSession(player, drone, true);
        try {
            Object spectator = enumValue("org.bukkit.GameMode", "SPECTATOR");
            call(PLAYER_API, player, "setGameMode", new Class<?>[]{spectator.getClass()}, spectator);
            float flySpeed = (float) effectiveManualSpeed(drone);
            call(PLAYER_API, player, "setFlySpeed", new Class<?>[]{float.class}, flySpeed);
            if (existing) teleport(player, drone.location);
            sessions.put(session.playerId, session);
            drone.pilot = session.playerId;
        } catch (Throwable error) {
            try { restoreSession(session, player, false); } catch (Throwable ignored) { }
            throw new IllegalStateException("Не удалось включить режим пилота", error);
        }
    }

    private void enterObserverSession(Object player, Drone drone) throws Exception {
        Session session = captureSession(player, drone, false);
        try {
            Object spectator = enumValue("org.bukkit.GameMode", "SPECTATOR");
            call(PLAYER_API, player, "setGameMode", new Class<?>[]{spectator.getClass()}, spectator);
            call(PLAYER_API, player, "setFlySpeed", new Class<?>[]{float.class}, 0.10f);
            session.viewDistanceChanged = setPlayerViewDistance(player, observerViewDistanceChunks);
            teleport(player, observerLocation(drone));
            sessions.put(session.playerId, session);
        } catch (Throwable error) {
            try { restoreSession(session, player, false); } catch (Throwable ignored) { }
            throw new IllegalStateException("Не удалось включить режим наблюдения", error);
        }
    }

    private Session captureSession(Object player, Drone drone, boolean pilot) throws Exception {
        Session session = new Session();
        session.playerId = uuid(player);
        session.droneId = drone.id;
        session.pilot = pilot;
        session.originalLocation = cloneLocation(call(PLAYER_API, player, "getLocation"));
        session.originalGameMode = call(PLAYER_API, player, "getGameMode");
        session.originalFlySpeed = number(player, "getFlySpeed").floatValue();
        session.originalAllowFlight = booleanValue(player, "getAllowFlight");
        session.originalFlying = booleanValue(player, "isFlying");
        session.originalViewDistance = getPlayerViewDistance(player);
        return session;
    }

    private void observe(CommandSender sender, String[] args) throws Exception {
        if (!requireUse(sender)) return;
        Object player = requirePlayer(sender);
        if (player == null) return;
        if (args.length != 2) {
            message(sender, "&eИспользование: /skyops observe <id>");
            return;
        }
        Integer id = parseInteger(args[1]);
        Drone drone = id == null ? null : drones.get(id);
        if (drone == null) {
            message(sender, "&cДрон с таким ID не найден.");
            return;
        }
        if (sessions.containsKey(uuid(player))) {
            message(sender, "&cСначала выйди из текущего режима: /skyops return");
            return;
        }
        enterObserverSession(player, drone);
        message(sender, "&aПодключено наблюдение за &f" + drone.label() + " &a#" + drone.id + ". Выход: /skyops return");
        Session observerSession = sessions.get(uuid(player));
        if (observerSession == null || !observerSession.viewDistanceChanged) {
            message(sender, "&eСервер не поддерживает индивидуальную дальность чанков. Измени view-distance в server.properties.");
        } else {
            message(sender, "&7Дальность чанков: &f" + observerViewDistanceChunks + " чанков.");
        }
        message(sender, "&7Отступ камеры: &f" + fmt(observerCameraDistance) + " блоков. Изменить: /skyops observerdistance <2-64>");
    }

    private void control(CommandSender sender, String[] args) throws Exception {
        if (!requireUse(sender)) return;
        Object player = requirePlayer(sender);
        if (player == null) return;
        if (args.length != 2 && args.length != 3) {
            message(sender, "&eИспользование: /skyops control <id> [free|precise]");
            return;
        }
        Integer id = parseInteger(args[1]);
        Drone drone = id == null ? null : drones.get(id);
        if (drone == null) {
            message(sender, "&cДрон с таким ID не найден.");
            return;
        }
        if (!ownsOrAdmin(sender, drone)) return;
        if (drone.pilot != null) {
            message(sender, "&cЭтот дрон уже управляется другим игроком.");
            return;
        }
        if (sessions.containsKey(uuid(player))) {
            message(sender, "&cСначала выйди из текущего режима: /skyops return");
            return;
        }
        if (args.length == 3) {
            ControlMode requestedMode = parseControlMode(args[2]);
            if (requestedMode == null) {
                message(sender, "&cРежим должен быть free или precise.");
                return;
            }
            drone.controlMode = requestedMode;
        }
        enterPilotSession(player, drone, true);
        notifyOwner(drone, "&aИгрок &f" + playerName(player) + " &aподключился к " + drone.label() + " #" + drone.id);
        message(sender, "&aРучное управление " + drone.label() + " #" + drone.id + " активировано. Режим: &f" + drone.controlMode.displayName + "&a. WASD, мышь, Space, Shift. /skyops return — выход.");
    }

    private void returnFromSession(CommandSender sender) throws Exception {
        Object player = requirePlayer(sender);
        if (player == null) return;
        Session session = sessions.get(uuid(player));
        if (session == null) {
            message(sender, "&cТы сейчас не управляешь дроном и не наблюдаешь за ним.");
            return;
        }
        Drone drone = drones.get(session.droneId);
        restoreSession(session, true);
        sessions.remove(session.playerId);
        if (session.pilot && drone != null && session.playerId.equals(drone.pilot)) {
            drone.pilot = null;
            drone.previousLocation = cloneLocation(drone.location);
            if (drone.type == DroneType.FPV) {
                notifyOwner(drone, "&eFPV #" + drone.id + " оставлен в режиме ожидания.");
            } else {
                notifyOwner(drone, "&aРучное управление Shahed #" + drone.id + " завершено. Автопилот продолжает полёт к цели.");
            }
        }
        message(sender, "&aВозврат выполнен.");
    }

    private void restoreSession(Session session, boolean notify) throws Exception {
        Object player = getPlayer(session.playerId);
        restoreSession(session, player, notify);
    }

    private void restoreSession(Session session, Object player, boolean notify) throws Exception {
        if (player == null) return;
        if (session.originalGameMode != null) {
            call(PLAYER_API, player, "setGameMode", new Class<?>[]{session.originalGameMode.getClass()}, session.originalGameMode);
        }
        call(PLAYER_API, player, "setFlySpeed", new Class<?>[]{float.class}, session.originalFlySpeed);
        call(PLAYER_API, player, "setAllowFlight", new Class<?>[]{boolean.class}, session.originalAllowFlight);
        if (session.originalAllowFlight) {
            call(PLAYER_API, player, "setFlying", new Class<?>[]{boolean.class}, session.originalFlying);
        }
        if (session.viewDistanceChanged && session.originalViewDistance != null) {
            setPlayerViewDistance(player, session.originalViewDistance);
        }
        teleport(player, session.originalLocation);
        if (notify) message((CommandSender) player, "&aРежим дрона завершён.");
    }

    // ---------------------------------------------------------------------
    // Drone tick, movement and impact
    // ---------------------------------------------------------------------

    private void tick() {
        try {
            for (Drone drone : new ArrayList<>(drones.values())) {
                try {
                    if (drone.pilot != null) tickControlled(drone);
                    else if (drone.type == DroneType.FPV) tickIdleFpv(drone);
                    else {
                        drone.positionUpdateCounter++;
                        if (drone.positionUpdateCounter >= shahedUpdateIntervalTicks) {
                            int elapsedTicks = drone.positionUpdateCounter;
                            drone.positionUpdateCounter = 0;
                            tickShahed(drone, elapsedTicks);
                        } else {
                            drone.animationTicks++;
                            playFlightSound(drone);
                        }
                    }
                } catch (Throwable error) {
                    logError("Ошибка обновления дрона #" + drone.id, error);
                    cancelDrone(drone, "ошибка обновления", true);
                }
            }
            tickObservers();
        } catch (Throwable error) {
            logError("Ошибка основного цикла SkyOps", error);
        }
    }

    private void tickIdleFpv(Drone drone) throws Exception {
        drone.idleTicks++;
        if (drone.idleTicks > 20 * 180) cancelDrone(drone, "время ожидания истекло", true);
    }

    /** The spectator camera is the pilot's first-person control surface for either drone type. */
    private void tickControlled(Drone drone) throws Exception {
        Object player = getPlayer(drone.pilot);
        if (player == null) {
            Session session = sessions.remove(drone.pilot);
            drone.pilot = null;
            drone.previousLocation = cloneLocation(drone.location);
            return;
        }

        Object current = call(PLAYER_API, player, "getEyeLocation");
        Object collision = findCollision(drone.world, drone.previousLocation, current);
        if (collision != null) {
            handleImpact(drone, collision, "столкновение с блоком");
            return;
        }
        if (findLivingEntityCollision(drone, current)) {
            handleImpact(drone, current, "контакт с сущностью");
            return;
        }
        double maxRange = drone.type == DroneType.FPV ? fpvRange : shahedRange;
        double travelled = distance(drone.origin, current);
        if (travelled > maxRange) {
            drone.location = cloneLocation(current);
            drone.previousLocation = cloneLocation(current);
            drone.lastYaw = number(current, "getYaw").floatValue();
            drone.lastPitch = number(current, "getPitch").floatValue();
            drone.animationTicks++;
            updateModel(drone, current);
            UUID pilot = drone.pilot;
            drone.pilot = null;
            Session session = sessions.remove(pilot);
            if (session != null) restoreSession(session, false);
            if (drone.type == DroneType.FPV) {
                messageById(pilot, "&cFPV #" + drone.id + " достиг максимальной дальности и перешёл в режим ожидания.");
            } else {
                messageById(pilot, "&cShahed #" + drone.id + " достиг максимальной дальности управления. Автопилот продолжает полёт.");
            }
            return;
        }

        drone.location = cloneLocation(current);
        drone.previousLocation = cloneLocation(current);
        drone.lastYaw = number(current, "getYaw").floatValue();
        drone.lastPitch = number(current, "getPitch").floatValue();
        drone.idleTicks = 0;
        drone.animationTicks++;
        if (shouldUpdateControlledModel(drone)) updateModel(drone, current);
        trail(drone);
        playFlightSound(drone);
    }

    private void tickShahed(Drone drone, int elapsedTicks) throws Exception {
        // Destination is a fixed coordinate snapshot. This method is called only
        // when the configured position-update interval has elapsed. Movement and
        // turn rates are scaled by elapsedTicks to preserve average speed.
        Object target = drone.targetLocation;
        if (target == null) {
            cancelDrone(drone, "координаты цели недоступны", true);
            return;
        }

        double cx = coordinate(drone.location, "getX");
        double cy = coordinate(drone.location, "getY");
        double cz = coordinate(drone.location, "getZ");
        double tx = coordinate(target, "getX");
        double ty = coordinate(target, "getY");
        double tz = coordinate(target, "getZ");

        double dx = tx - cx;
        double dy = ty - cy;
        double dz = tz - cz;
        double distanceToTarget = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (sounds && layeredSounds && !drone.diveSounded && distanceToTarget < 50.0) {
            // Terminal dive: the characteristic descending whistle heard by everyone nearby.
            drone.diveSounded = true;
            Object at = cloneLocation(drone.location);
            playSound(drone.world, at, "minecraft:entity.phantom.swoop", 4.0f, 0.5f);
            later(10, () -> playSound(drone.world, at, "minecraft:entity.phantom.swoop", 4.0f, 0.7f));
        }
        double step = Math.min(shahedSpeed * Math.max(1, elapsedTicks), distanceToTarget);
        if (distanceToTarget <= Math.max(0.35, step + 0.025)) {
            Object impact = newLocation(drone.world, tx, ty, tz, drone.lastYaw, drone.lastPitch);
            Object collision = findCollision(drone.world, drone.location, impact);
            if (collision != null) {
                handleImpact(drone, collision, "столкновение с блоком");
            } else {
                Object entityImpact = findLivingEntityCollisionAlongPath(drone, drone.location, impact);
                handleImpact(drone, entityImpact == null ? impact : entityImpact,
                        entityImpact == null ? "достижение заданных координат" : "контакт с сущностью");
            }
            return;
        }

        // Desired heading is refreshed on each configured position update; the nose
        // turns gradually instead of snapping instantly to the destination.
        double desiredYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double horizontal = Math.hypot(dx, dz);
        double desiredPitch = -Math.toDegrees(Math.atan2(dy, Math.max(0.0001, horizontal)));
        drone.navigationYaw = (float) desiredYaw;
        drone.navigationPitch = (float) desiredPitch;

        double turnRatePerTick = shahedTurnDegreesPerTick;
        if (distanceToTarget < 12.0) {
            turnRatePerTick = Math.min(42.0, turnRatePerTick + (12.0 - distanceToTarget) * 2.0);
        }
        double turnRate = Math.min(180.0, turnRatePerTick * Math.max(1, elapsedTicks));
        drone.lastYaw = approachAngle(drone.lastYaw, drone.navigationYaw, (float) turnRate);
        drone.lastPitch = approachValue(drone.lastPitch, drone.navigationPitch,
                (float) Math.min(90.0, turnRate * 0.75));

        double[] heading = directionFromHeading(drone.lastYaw, drone.lastPitch);
        double[] direct = new double[]{dx / distanceToTarget, dy / distanceToTarget, dz / distanceToTarget};

        // Far from the target the Shahed follows its smoothed nose direction.
        // Near the target movement gradually aligns with the exact coordinate so it
        // cannot orbit around or repeatedly overshoot the destination.
        double directWeight = clamp((8.0 - distanceToTarget) / 7.0, 0.0, 1.0) * 0.88;
        double mx = heading[0] * (1.0 - directWeight) + direct[0] * directWeight;
        double my = heading[1] * (1.0 - directWeight) + direct[1] * directWeight;
        double mz = heading[2] * (1.0 - directWeight) + direct[2] * directWeight;
        double movementLength = Math.sqrt(mx * mx + my * my + mz * mz);
        if (movementLength < 0.0001) {
            mx = direct[0]; my = direct[1]; mz = direct[2];
            movementLength = 1.0;
        }
        mx /= movementLength;
        my /= movementLength;
        mz /= movementLength;

        double nx = cx + mx * step;
        double ny = cy + my * step;
        double nz = cz + mz * step;
        Object next = newLocation(drone.world, nx, ny, nz, drone.lastYaw, drone.lastPitch);

        // Swept collision tests cover the full segment since the previous update.
        Object collision = findCollision(drone.world, drone.location, next);
        if (collision != null) {
            handleImpact(drone, collision, "столкновение с блоком");
            return;
        }
        Object entityImpact = findLivingEntityCollisionAlongPath(drone, drone.location, next);
        if (entityImpact != null) {
            handleImpact(drone, entityImpact, "контакт с сущностью");
            return;
        }
        if (distance(drone.origin, next) > shahedRange) {
            cancelDrone(drone, "достигнута максимальная дальность", true);
            return;
        }

        drone.previousLocation = cloneLocation(drone.location);
        drone.location = next;
        drone.animationTicks += Math.max(1, elapsedTicks);
        updateModel(drone, next);
        trail(drone);
        playFlightSound(drone);
    }

    private boolean shouldUpdateControlledModel(Drone drone) {
        drone.modelUpdateCounter++;
        if (drone.modelUpdateCounter >= modelUpdateIntervalTicks) {
            drone.modelUpdateCounter = 0;
            return true;
        }
        return false;
    }

    private void tickObservers() throws Exception {
        for (Session session : new ArrayList<>(sessions.values())) {
            if (session.pilot) continue;
            Object player = getPlayer(session.playerId);
            Drone drone = drones.get(session.droneId);
            if (player == null) {
                sessions.remove(session.playerId);
                continue;
            }
            if (drone == null) {
                sessions.remove(session.playerId);
                restoreSession(session, false);
                continue;
            }
            teleport(player, observerLocation(drone));
        }
    }

    private Object observerLocation(Drone drone) throws Exception {
        double yawRad = Math.toRadians(drone.lastYaw);
        double pitchRad = Math.toRadians(drone.lastPitch);
        double dx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * Math.cos(pitchRad);
        double x = coordinate(drone.location, "getX") - dx * observerCameraDistance;
        double y = coordinate(drone.location, "getY") - dy * observerCameraDistance + 0.35;
        double z = coordinate(drone.location, "getZ") - dz * observerCameraDistance;
        float cameraYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float cameraPitch = (float) -Math.toDegrees(Math.asin(clamp(dy, -1.0, 1.0)));
        return newLocation(drone.world, x, y, z, cameraYaw, cameraPitch);
    }

    private Object findCollision(Object world, Object from, Object to) throws Exception {
        double ax = coordinate(from, "getX");
        double ay = coordinate(from, "getY");
        double az = coordinate(from, "getZ");
        double bx = coordinate(to, "getX");
        double by = coordinate(to, "getY");
        double bz = coordinate(to, "getZ");
        double length = Math.sqrt(sq(bx - ax) + sq(by - ay) + sq(bz - az));
        int samples = Math.max(1, (int) Math.ceil(length / 0.22));
        for (int i = 1; i <= samples; i++) {
            double t = (double) i / samples;
            double x = ax + (bx - ax) * t;
            double y = ay + (by - ay) * t;
            double z = az + (bz - az) * t;
            if (!isPassable(world, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z))) {
                return newLocation(world, x, y, z, number(to, "getYaw").floatValue(), number(to, "getPitch").floatValue());
            }
        }
        return null;
    }

    private boolean isPassable(Object world, int x, int y, int z) throws Exception {
        Object block = call(WORLD_API, world, "getBlockAt", new Class<?>[]{int.class, int.class, int.class}, x, y, z);
        try {
            return (Boolean) call("org.bukkit.block.Block", block, "isPassable");
        } catch (NoSuchMethodException ignored) {
            Object material = call("org.bukkit.block.Block", block, "getType");
            return (Boolean) call("org.bukkit.Material", material, "isAir");
        }
    }

    private Object findLivingEntityCollisionAlongPath(Drone drone, Object from, Object to) throws Exception {
        double ax = coordinate(from, "getX");
        double ay = coordinate(from, "getY");
        double az = coordinate(from, "getZ");
        double bx = coordinate(to, "getX");
        double by = coordinate(to, "getY");
        double bz = coordinate(to, "getZ");
        double length = Math.sqrt(sq(bx - ax) + sq(by - ay) + sq(bz - az));
        int samples = Math.max(1, (int) Math.ceil(length / 0.8));
        for (int i = 1; i <= samples; i++) {
            double t = (double) i / samples;
            Object point = newLocation(drone.world,
                    ax + (bx - ax) * t,
                    ay + (by - ay) * t,
                    az + (bz - az) * t,
                    drone.lastYaw, drone.lastPitch);
            if (findLivingEntityCollision(drone, point)) return point;
        }
        return null;
    }

    private boolean findLivingEntityCollision(Drone drone, Object location) throws Exception {
        Collection<?> nearby = (Collection<?>) call(WORLD_API, drone.world, "getNearbyEntities",
                new Class<?>[]{classFor(LOCATION_API), double.class, double.class, double.class},
                location, 0.65, 0.65, 0.65);
        for (Object entity : nearby) {
            if (isModelEntity(drone, entity)) continue;
            if (!classFor("org.bukkit.entity.LivingEntity").isInstance(entity)) continue;
            UUID entityId = (UUID) call(ENTITY_API, entity, "getUniqueId");
            if (drone.owner.equals(entityId)) continue;
            if (drone.pilot != null && drone.pilot.equals(entityId)) continue;
            if (classFor(PLAYER_API).isInstance(entity)) {
                Object mode = call(PLAYER_API, entity, "getGameMode");
                if ("SPECTATOR".equals(String.valueOf(mode))) continue;
            }
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // Detonation and block effects
    // ---------------------------------------------------------------------

    private void handleImpact(Drone drone, Object location, String reason) throws Exception {
        if (fuseOnImpact) detonate(drone, location, reason);
        else cancelDrone(drone, reason + " (подрыв при касании выключен)", true);
    }

    private void detonate(Drone drone, Object location, String reason) throws Exception {
        if (!drones.containsKey(drone.id)) return;
        double power = drone.type == DroneType.FPV ? fpvPower : shahedPower;
        int blockRadius = drone.type == DroneType.FPV ? fpvBlockRadius : shahedBlockRadius;
        Object center = cloneLocation(location);

        if (damage) {
            try {
                call(WORLD_API, drone.world, "createExplosion",
                        new Class<?>[]{classFor(LOCATION_API), float.class, boolean.class, boolean.class},
                        center, (float) power, false, false);
            } catch (Throwable error) {
                logError("Не удалось создать игровой взрыв для дрона #" + drone.id, error);
            }
        }
        if (particles) startExplosionEffect(drone.world, center, drone.type);
        if (sounds) playExplosionSounds(drone.world, center, drone.type);
        if (destroyBlocks && blockRadius > 0) scheduleBlockDestruction(drone.world, center, blockRadius);

        notifyOwner(drone, "&c" + drone.label() + " #" + drone.id + " подорван: " + reason + ".");
        restoreDroneSessions(drone);
        removeModel(drone);
        drones.remove(drone.id);
    }

    private void startExplosionEffect(Object world, Object center, DroneType type) {
        final int frames = type == DroneType.FPV ? 24 : 34;
        final Object debris = impactBlockData(world, center);
        final Object[] taskHolder = new Object[1];
        final int[] frame = new int[]{0};
        final Runnable[] effectHolder = new Runnable[1];
        effectHolder[0] = () -> {
            try {
                renderExplosionFrame(world, center, type, frame[0], debris);
                frame[0]++;
                if (frame[0] >= frames && taskHolder[0] != null) {
                    cancelTaskFromRunnable(effectHolder[0]);
                    effectTasks.remove(taskHolder[0]);
                }
            } catch (Throwable error) {
                logError("Ошибка анимации взрыва SkyOps", error);
                if (taskHolder[0] != null) {
                    cancelTaskFromRunnable(effectHolder[0]);
                    effectTasks.remove(taskHolder[0]);
                }
            }
        };
        try {
            taskHolder[0] = scheduleRepeating(effectHolder[0], 1L, 1L);
            effectTasks.add(taskHolder[0]);
        } catch (Throwable error) {
            logError("Не удалось запустить анимацию взрыва", error);
            try { renderExplosionFrame(world, center, type, 0, debris); }
            catch (Throwable fallbackError) { logError("Не удалось показать эффект взрыва", fallbackError); }
        }
    }

    /** BlockData of the surface that was hit (used for flying debris); null when nothing solid is nearby. */
    private Object impactBlockData(Object world, Object center) {
        try {
            int x = (int) Math.floor(coordinate(center, "getX"));
            int y = (int) Math.floor(coordinate(center, "getY"));
            int z = (int) Math.floor(coordinate(center, "getZ"));
            int[][] around = {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int dy = 0; dy >= -2; dy--) {
                for (int[] offset : around) {
                    Object block = call(WORLD_API, world, "getBlockAt",
                            new Class<?>[]{int.class, int.class, int.class}, x + offset[0], y + dy, z + offset[1]);
                    Object type = call("org.bukkit.block.Block", block, "getType");
                    if ((Boolean) call("org.bukkit.Material", type, "isSolid")) {
                        return call("org.bukkit.block.Block", block, "getBlockData");
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private int amount(int base, double scale) {
        return Math.max(1, (int) Math.round(base * scale * explosionQuality));
    }

    private void renderExplosionFrame(Object world, Object center, DroneType type, int frame, Object debris) throws Exception {
        double cx = coordinate(center, "getX");
        double cy = coordinate(center, "getY");
        double cz = coordinate(center, "getZ");
        boolean big = type == DroneType.SHAHED;
        double sc = big ? 1.0 : 0.65;
        int frames = big ? 34 : 24;

        if (frame == 0) {
            // Initial blast: fireball, sparks, shockwave flash and debris thrown from the impact surface.
            if (big) spawnParticle(world, "EXPLOSION_EMITTER", center, 1);
            else spawnParticle(world, "EXPLOSION", center, 2);
            spawnParticleArea(world, "FLAME", center, amount(70, sc), 1.3 * sc, 1.0 * sc, 1.3 * sc, 0.14);
            spawnParticleArea(world, "LAVA", center, amount(16, sc), 1.0 * sc, 0.8 * sc, 1.0 * sc, 0.0);
            spawnParticleArea(world, "FIREWORK", center, amount(60, sc), 1.2 * sc, 1.0 * sc, 1.2 * sc, 0.32);
            spawnParticleArea(world, "ELECTRIC_SPARK", center, amount(40, sc), 1.4 * sc, 1.1 * sc, 1.4 * sc, 0.22);
            spawnParticleArea(world, "CLOUD", center, amount(50, sc), 1.2 * sc, 0.9 * sc, 1.2 * sc, 0.09);
            spawnParticleArea(world, "LARGE_SMOKE", center, amount(24, sc), 0.9 * sc, 0.7 * sc, 0.9 * sc, 0.03);
            if (big) spawnParticle(world, "SONIC_BOOM", center, 1);
            spawnParticleData(world, "BLOCK", center, amount(80, sc), 1.0 * sc, 0.5 * sc, 1.0 * sc, 0.45, debris);
        }

        // Expanding fireball shell (Fibonacci sphere): flame first, then smoke.
        if (frame >= 1 && frame <= 6) {
            double r = 0.5 + frame * 0.45 * sc;
            int points = amount(26, sc);
            for (int i = 0; i < points; i++) {
                double yy = 1.0 - 2.0 * (i + 0.5) / points;
                double rr = Math.sqrt(Math.max(0.0, 1.0 - yy * yy));
                double theta = i * 2.399963 + frame * 0.5;
                Object point = newLocation(world, cx + Math.cos(theta) * rr * r, cy + 0.4 + yy * r * 0.8,
                        cz + Math.sin(theta) * rr * r, 0f, 0f);
                spawnParticleArea(world, frame <= 3 ? "FLAME" : "LARGE_SMOKE", point, 1, 0.05, 0.05, 0.05, 0.01);
            }
        }

        // Ground shockwave: ring of dust and flame racing outwards.
        if (frame <= 12) {
            double radius = 0.6 + frame * 0.55 * sc;
            int points = amount(34, sc);
            for (int i = 0; i < points; i++) {
                double angle = (Math.PI * 2.0 * i) / points;
                double dx = Math.cos(angle), dz = Math.sin(angle);
                Object point = newLocation(world, cx + dx * radius, cy + 0.15, cz + dz * radius, 0f, 0f);
                spawnParticleArea(world, frame < 4 ? "FLAME" : "CLOUD", point, 0, dx, 0.05, dz, 0.25 * sc);
            }
        }

        // Debris dust falling back down.
        if (frame >= 1 && frame <= 12 && debris != null) {
            Object above = newLocation(world, cx, cy + 1.4 * sc, cz, 0f, 0f);
            spawnParticleData(world, "FALLING_DUST", above, amount(5, sc), 1.6 * sc, 0.3, 1.6 * sc, 0.0, debris);
        }

        // Mushroom cloud: rising stem and an expanding glowing cap.
        if (frame >= 3 && frame <= frames - 6) {
            int t = frame - 3;
            double height = 0.6 + t * 0.5 * sc;
            double capRadius = Math.min(3.4 * sc, 0.7 + t * 0.2 * sc);
            if (frame % 2 == 1) {
                for (double yy = 0.3; yy < height; yy += 0.9) {
                    Object stem = newLocation(world, cx, cy + yy, cz, 0f, 0f);
                    spawnParticleArea(world, "LARGE_SMOKE", stem, amount(2, sc), 0.35 * sc, 0.2, 0.35 * sc, 0.005);
                }
            }
            Object top = newLocation(world, cx, cy + height, cz, 0f, 0f);
            spawnParticleArea(world, t < 8 ? "FLAME" : "LARGE_SMOKE", top, amount(10, sc),
                    capRadius * 0.6, capRadius * 0.35, capRadius * 0.6, 0.01);
            spawnParticleArea(world, "CLOUD", top, amount(6, sc), capRadius * 0.5, 0.3, capRadius * 0.5, 0.01);
            int ring = amount(20, sc);
            for (int k = 0; k < ring; k++) {
                double angle = (Math.PI * 2.0 * k) / ring;
                Object point = newLocation(world, cx + Math.cos(angle) * capRadius,
                        cy + height + Math.sin(angle * 3.0 + t) * 0.1, cz + Math.sin(angle) * capRadius, 0f, 0f);
                spawnParticleArea(world, "CLOUD", point, 1, 0.03, 0.03, 0.03, 0.0);
            }
        }

        // Embers, small ground fires and lingering smoke.
        if (frame >= 2 && frame <= frames - 10) {
            spawnParticleArea(world, "LAVA", center, amount(2, sc), 1.0 * sc, 0.5 * sc, 1.0 * sc, 0.0);
        }
        if (frame >= 4 && frame <= frames - 8) {
            spawnParticleArea(world, "SMALL_FLAME", center, amount(6, sc), 1.2 * sc, 0.1, 1.2 * sc, 0.01);
        }
        if (frame >= 6) {
            spawnParticleArea(world, "SMOKE", center, amount(4, sc), 0.8 * sc, 0.3, 0.8 * sc, 0.04);
        }
    }

    /** Particle constant lookup that works whether Particle is an enum or a registry-backed class. */
    private static Object particleValue(String name) throws Exception {
        Class<?> particleClass = classFor("org.bukkit.Particle");
        if (particleClass.isEnum()) return enumValue("org.bukkit.Particle", name);
        return particleClass.getField(name).get(null);
    }

    private void spawnParticleArea(Object world, String particleName, Object location, int count,
                                   double offsetX, double offsetY, double offsetZ, double extra) {
        try {
            Object particle = particleValue(particleName);
            if (particleAreaMethod == null) {
                particleAreaMethod = classFor(WORLD_API).getMethod("spawnParticle", classFor("org.bukkit.Particle"),
                        classFor(LOCATION_API), int.class, double.class, double.class, double.class, double.class);
            }
            particleAreaMethod.invoke(world, particle, location, count, offsetX, offsetY, offsetZ, extra);
        } catch (NoSuchMethodException ignored) {
            spawnParticle(world, particleName, location, count);
        } catch (Throwable ignored) {
            // Some particle names/types vary between server implementations; the rest of the blast continues.
        }
    }

    /** Particles that need extra data (BLOCK, FALLING_DUST). Skipped when no data is available. */
    private void spawnParticleData(Object world, String particleName, Object location, int count,
                                   double offsetX, double offsetY, double offsetZ, double extra, Object data) {
        if (data == null) return;
        try {
            Object particle = particleValue(particleName);
            if (particleDataMethod == null) {
                particleDataMethod = classFor(WORLD_API).getMethod("spawnParticle", classFor("org.bukkit.Particle"),
                        classFor(LOCATION_API), int.class, double.class, double.class, double.class, double.class, Object.class);
            }
            particleDataMethod.invoke(world, particle, location, count, offsetX, offsetY, offsetZ, extra, data);
        } catch (Throwable ignored) { }
    }

    private void scheduleBlockDestruction(Object world, Object center, int radius) throws Exception {
        List<int[]> coordinates = new ArrayList<>();
        int cx = (int) Math.floor(coordinate(center, "getX"));
        int cy = (int) Math.floor(coordinate(center, "getY"));
        int cz = (int) Math.floor(coordinate(center, "getZ"));
        int radiusSquared = radius * radius;
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    if (x * x + y * y + z * z <= radiusSquared) coordinates.add(new int[]{cx + x, cy + y, cz + z});
                }
            }
        }

        Object materialAir = enumValue("org.bukkit.Material", "AIR");
        Runnable blockRunnable = new Runnable() {
            private int index;
            private boolean finished;

            @Override
            public void run() {
                if (finished) return;
                try {
                    int end = Math.min(index + blocksPerTick, coordinates.size());
                    for (; index < end; index++) {
                        int[] p = coordinates.get(index);
                        Object block = call(WORLD_API, world, "getBlockAt", new Class<?>[]{int.class, int.class, int.class}, p[0], p[1], p[2]);
                        Object type = call("org.bukkit.block.Block", block, "getType");
                        String name = String.valueOf(type);
                        boolean air = (Boolean) call("org.bukkit.Material", type, "isAir");
                        if (!air && !name.equals("BEDROCK") && !name.equals("BARRIER")
                                && !name.equals("END_PORTAL") && !name.equals("END_GATEWAY")) {
                            call("org.bukkit.block.Block", block, "setType",
                                    new Class<?>[]{classFor("org.bukkit.Material"), boolean.class}, materialAir, false);
                        }
                    }
                    if (index >= coordinates.size()) {
                        finished = true;
                        cancelTaskFromRunnable(this);
                    }
                } catch (Throwable error) {
                    finished = true;
                    logError("Ошибка разрушения блоков", error);
                    cancelTaskFromRunnable(this);
                }
            }
        };
        Object task = scheduleRepeating(blockRunnable, 1L, 1L);
        blockTasks.add(task);
    }

    // Map runnable identity to task identity so a repeating break task can cancel itself.
    private final Map<Runnable, Object> runnableTasks = new HashMap<>();

    private void cancelTaskFromRunnable(Runnable runnable) {
        Object task = runnableTasks.remove(runnable);
        if (task != null) {
            cancelTask(task);
            blockTasks.remove(task);
            effectTasks.remove(task);
        }
    }

    private void cancelDrone(Drone drone, String reason, boolean notify) throws Exception {
        if (!drones.containsKey(drone.id)) return;
        if (notify) notifyOwner(drone, "&e" + drone.label() + " #" + drone.id + " завершён: " + reason + ".");
        restoreDroneSessions(drone);
        removeModel(drone);
        drones.remove(drone.id);
    }

    private void restoreDroneSessions(Drone drone) {
        for (Session session : new ArrayList<>(sessions.values())) {
            if (session.droneId != drone.id) continue;
            sessions.remove(session.playerId);
            try {
                restoreSession(session, true);
            } catch (Throwable error) {
                logError("Не удалось вернуть игрока из режима дрона", error);
            }
        }
        drone.pilot = null;
    }

    // ---------------------------------------------------------------------
    // Visual model and effects
    // ---------------------------------------------------------------------

    private boolean spawnModel(Drone drone, String displayName) {
        if (!modelsEnabled) return true;
        boolean detailed = displayModels && detailedModels;
        List<PartSpec> specs = detailed
                ? (drone.type == DroneType.FPV ? fpvDetailedSpecs() : shahedDetailedSpecs())
                : (drone.type == DroneType.FPV ? fpvModelSpecs() : shahedModelSpecs());
        List<ModelPart> created = new ArrayList<>();
        try {
            for (int i = 0; i < specs.size(); i++) {
                PartSpec spec = specs.get(i);
                Object partLocation = modelPartLocation(drone, drone.location, spec.x, spec.y, spec.z, 0);
                Object material = enumValue("org.bukkit.Material", spec.material);
                Object blockData = classFor("org.bukkit.Bukkit")
                        .getMethod("createBlockData", classFor("org.bukkit.Material"))
                        .invoke(null, material);
                Object entity = spawnPartEntity(drone.world, partLocation, blockData, spec);
                if (detailed && !displayModels) {
                    // BlockDisplay turned out to be unavailable: rebuild the simple FallingBlock model instead.
                    try { call(ENTITY_API, entity, "remove"); } catch (Throwable ignored) { }
                    for (ModelPart part : created) {
                        try { call(ENTITY_API, part.entity, "remove"); } catch (Throwable ignored) { }
                    }
                    return spawnModel(drone, displayName);
                }
                call(ENTITY_API, entity, "setGravity", new Class<?>[]{boolean.class}, false);
                call(ENTITY_API, entity, "setInvulnerable", new Class<?>[]{boolean.class}, true);
                call(ENTITY_API, entity, "setPersistent", new Class<?>[]{boolean.class}, false);
                call(ENTITY_API, entity, "setSilent", new Class<?>[]{boolean.class}, true);
                if (i == 0) {
                    call(ENTITY_API, entity, "setCustomName", new Class<?>[]{String.class}, displayName);
                    call(ENTITY_API, entity, "setCustomNameVisible", new Class<?>[]{boolean.class}, true);
                }
                created.add(new ModelPart(entity, spec, displayModels));
            }
            drone.modelParts.addAll(created);
            updateModel(drone, drone.location);
            return true;
        } catch (Throwable error) {
            for (ModelPart part : created) {
                try { call(ENTITY_API, part.entity, "remove"); } catch (Throwable ignored) { }
            }
            logError("Не удалось создать модель " + drone.label(), error);
            return false;
        }
    }

    private List<PartSpec> fpvModelSpecs() {
        List<PartSpec> parts = new ArrayList<>();
        parts.add(new PartSpec(fpvBodyMaterial, 0, 0, 0, false, 0));
        parts.add(new PartSpec(fpvDetailMaterial, 0, 0.05, 0.62, false, 0));
        parts.add(new PartSpec(fpvDetailMaterial, -0.62, 0, 0, false, 0));
        parts.add(new PartSpec(fpvDetailMaterial, 0.62, 0, 0, false, 0));
        parts.add(new PartSpec(fpvDetailMaterial, 0, 0, -0.62, false, 0));
        parts.add(new PartSpec(fpvRotorMaterial, -0.92, 0.08, -0.82, true, 0));
        parts.add(new PartSpec(fpvRotorMaterial, 0.92, 0.08, -0.82, true, 1.57));
        parts.add(new PartSpec(fpvRotorMaterial, -0.92, 0.08, 0.82, true, 3.14));
        parts.add(new PartSpec(fpvRotorMaterial, 0.92, 0.08, 0.82, true, 4.71));
        return parts;
    }

    /** Detailed Shahed: fuselage, warhead, stepped delta wing, tip fins, engine and spinning propeller. */
    private List<PartSpec> shahedDetailedSpecs() {
        List<PartSpec> p = new ArrayList<>();
        String body = shahedBodyMaterial, nose = shahedNoseMaterial, wing = shahedWingMaterial;
        String engine = shahedEngineMaterial, prop = shahedPropMaterial;
        p.add(PartSpec.box(body, 0, 0, 0.0, 0.50, 0.50, 1.80));            // fuselage (carries the name tag)
        p.add(PartSpec.box(body, 0, 0, -1.10, 0.38, 0.38, 0.60));          // rear taper
        p.add(PartSpec.box(body, 0, 0, -1.50, 0.26, 0.26, 0.30));          // tail boom
        p.add(PartSpec.box(nose, 0, 0, 1.05, 0.52, 0.52, 0.30));           // warhead band
        p.add(PartSpec.box(nose, 0, 0, 1.32, 0.38, 0.38, 0.26));           // nose cone
        p.add(PartSpec.box(engine, 0, 0, 1.52, 0.18, 0.18, 0.18));         // nose tip
        p.add(PartSpec.box(wing, 0, -0.040, 0.35, 0.70, 0.06, 0.45));      // delta wing, front to back
        p.add(PartSpec.box(wing, 0, -0.035, -0.05, 1.40, 0.06, 0.45));
        p.add(PartSpec.box(wing, 0, -0.030, -0.45, 2.10, 0.06, 0.45));
        p.add(PartSpec.box(wing, 0, -0.025, -0.85, 2.80, 0.06, 0.45));
        p.add(PartSpec.turned(wing, -1.38, 0.20, -0.85, 0.06, 0.50, 0.42, 'Z', 10)); // tip fins
        p.add(PartSpec.turned(wing, 1.38, 0.20, -0.85, 0.06, 0.50, 0.42, 'Z', -10));
        p.add(PartSpec.box(engine, 0, 0, -1.72, 0.34, 0.34, 0.22));        // engine housing
        p.add(PartSpec.box(engine, 0, 0, -1.90, 0.14, 0.14, 0.14));        // propeller hub
        p.add(PartSpec.spinning(prop, 0, 0, -1.97, 1.10, 0.07, 0.035, 'Z', 0.0, 0.9)); // pusher propeller
        return p;
    }

    /** Detailed FPV: quad frame with X arms, motors, battery, camera with lens and four spinning props. */
    private List<PartSpec> fpvDetailedSpecs() {
        List<PartSpec> p = new ArrayList<>();
        String body = fpvBodyMaterial, detail = fpvDetailMaterial, rotor = fpvRotorMaterial;
        p.add(PartSpec.box(body, 0, 0, 0, 0.50, 0.20, 0.85));              // main frame (carries the name tag)
        p.add(PartSpec.box(detail, 0, 0.16, -0.08, 0.30, 0.12, 0.50));     // battery
        p.add(PartSpec.box(detail, 0, 0.02, 0.50, 0.30, 0.24, 0.20));      // camera housing
        p.add(PartSpec.box(fpvLensMaterial, 0, 0.03, 0.63, 0.17, 0.17, 0.06)); // lens
        p.add(PartSpec.turned(body, 0, -0.03, 0, 1.70, 0.06, 0.10, 'Y', 45));  // arms
        p.add(PartSpec.turned(body, 0, -0.04, 0, 1.70, 0.06, 0.10, 'Y', -45));
        double a = 0.60;
        p.add(PartSpec.box(detail, -a, 0.0, a, 0.16, 0.14, 0.16));         // motors
        p.add(PartSpec.box(detail, a, 0.0, a, 0.16, 0.14, 0.16));
        p.add(PartSpec.box(detail, -a, 0.0, -a, 0.16, 0.14, 0.16));
        p.add(PartSpec.box(detail, a, 0.0, -a, 0.16, 0.14, 0.16));
        p.add(PartSpec.spinning(rotor, -a, 0.10, a, 0.70, 0.015, 0.07, 'Y', 0.0, 1.3));    // propellers
        p.add(PartSpec.spinning(rotor, a, 0.10, a, 0.70, 0.015, 0.07, 'Y', 0.8, -1.3));
        p.add(PartSpec.spinning(rotor, -a, 0.10, -a, 0.70, 0.015, 0.07, 'Y', 1.6, -1.3));
        p.add(PartSpec.spinning(rotor, a, 0.10, -a, 0.70, 0.015, 0.07, 'Y', 2.4, 1.3));
        return p;
    }

    private List<PartSpec> shahedModelSpecs() {
        List<PartSpec> parts = new ArrayList<>();
        parts.add(new PartSpec(shahedBodyMaterial, 0, 0, 0, false, 0));
        parts.add(new PartSpec(shahedNoseMaterial, 0, 0, 0.68, false, 0));
        parts.add(new PartSpec(shahedBodyMaterial, 0, 0, -0.68, false, 0));
        parts.add(new PartSpec(shahedWingMaterial, -0.72, 0, -0.12, false, 0));
        parts.add(new PartSpec(shahedWingMaterial, 0.72, 0, -0.12, false, 0));
        parts.add(new PartSpec(shahedWingMaterial, 0, 0.35, -0.78, false, 0));
        return parts;
    }

    private Object spawnPartEntity(Object world, Object partLocation, Object blockData, PartSpec spec) throws Exception {
        if (displayModels) {
            try {
                return spawnDisplayPart(world, partLocation, blockData, spec);
            } catch (Exception error) {
                displayModels = false;
                logError("BLOCK_DISPLAY недоступен на этом сервере, использую FallingBlock (до /skyops reload)", error);
            }
        }
        return spawnFallingPart(world, partLocation, blockData);
    }

    private Object spawnFallingPart(Object world, Object partLocation, Object blockData) throws Exception {
        Object entity = call(WORLD_API, world, "spawnFallingBlock",
                new Class<?>[]{classFor(LOCATION_API), classFor("org.bukkit.block.data.BlockData")},
                partLocation, blockData);
        call("org.bukkit.entity.FallingBlock", entity, "setDropItem", new Class<?>[]{boolean.class}, false);
        call("org.bukkit.entity.FallingBlock", entity, "setCancelDrop", new Class<?>[]{boolean.class}, true);
        call("org.bukkit.entity.FallingBlock", entity, "setHurtEntities", new Class<?>[]{boolean.class}, false);
        return entity;
    }

    /**
     * BlockDisplay is synced to clients every tick (FallingBlock only every 20 ticks), supports
     * client-side interpolation, per-axis scale and real rotation.
     */
    private Object spawnDisplayPart(Object world, Object partLocation, Object blockData, PartSpec spec) throws Exception {
        Class<?> displayClass = classFor("org.bukkit.entity.BlockDisplay");
        Object entity = classFor(WORLD_API).getMethod("spawn", classFor(LOCATION_API), Class.class)
                .invoke(world, partLocation, displayClass);
        try {
            call("org.bukkit.entity.BlockDisplay", entity, "setBlock",
                    new Class<?>[]{classFor("org.bukkit.block.data.BlockData")}, blockData);
            double angle = spec.spinSpeed != 0.0 ? spec.phase : Math.toRadians(spec.angleDeg);
            applyDisplayTransformation(entity, spec, angle);

            int duration = displayTeleportDuration >= 0
                    ? displayTeleportDuration
                    : Math.max(modelUpdateIntervalTicks, shahedUpdateIntervalTicks);
            call("org.bukkit.entity.Display", entity, "setTeleportDuration", new Class<?>[]{int.class}, clamp(duration, 0, 59));
            call("org.bukkit.entity.Display", entity, "setViewRange", new Class<?>[]{float.class}, (float) displayViewRange);
            if (spec.spinSpeed != 0.0) {
                call("org.bukkit.entity.Display", entity, "setInterpolationDuration", new Class<?>[]{int.class}, 1);
            }
            return entity;
        } catch (Exception error) {
            try { call(ENTITY_API, entity, "remove"); } catch (Throwable ignored) { }
            throw error;
        }
    }

    /** Scale + rotation around the block's own centre, so the centre always stays on the entity position. */
    private void applyDisplayTransformation(Object entity, PartSpec spec, double angleRad) throws Exception {
        float sx = (float) (spec.sx * displayBlockScale);
        float sy = (float) (spec.sy * displayBlockScale);
        float sz = (float) (spec.sz * displayBlockScale);
        double hx = sx / 2.0, hy = sy / 2.0, hz = sz / 2.0;
        double tx = hx, ty = hy, tz = hz;

        Class<?> vector = classFor("org.joml.Vector3f");
        Class<?> quaternion = classFor("org.joml.Quaternionf");
        Object leftRotation = quaternion.getConstructor().newInstance();
        Object rightRotation = quaternion.getConstructor().newInstance();
        double cos = Math.cos(angleRad), sin = Math.sin(angleRad);
        if (spec.axis == 'Y') {
            quaternion.getMethod("rotationY", float.class).invoke(leftRotation, (float) angleRad);
            tx = hx * cos + hz * sin;
            tz = -hx * sin + hz * cos;
        } else if (spec.axis == 'Z') {
            quaternion.getMethod("rotationZ", float.class).invoke(leftRotation, (float) angleRad);
            tx = hx * cos - hy * sin;
            ty = hx * sin + hy * cos;
        }
        Object translation = vector.getConstructor(float.class, float.class, float.class)
                .newInstance((float) -tx, (float) -ty, (float) -tz);
        Object scale = vector.getConstructor(float.class, float.class, float.class).newInstance(sx, sy, sz);
        Class<?> transformationClass = classFor("org.bukkit.util.Transformation");
        Object transformation = transformationClass.getConstructor(vector, quaternion, vector, quaternion)
                .newInstance(translation, leftRotation, scale, rightRotation);
        call("org.bukkit.entity.Display", entity, "setTransformation", new Class<?>[]{transformationClass}, transformation);
    }

    private Object modelPartLocation(Drone drone, Object origin, double localX, double localY,
                                     double localZ, double animatedPhase) throws Exception {
        float modelYaw = drone.lastModelLocation == null ? drone.lastYaw : drone.lastModelYaw;
        float modelPitch = drone.lastModelLocation == null ? drone.lastPitch : drone.lastModelPitch;
        double yaw = Math.toRadians(modelYaw);
        double pitch = Math.toRadians(modelPitch);
        double fx = -Math.sin(yaw) * Math.cos(pitch);
        double fy = -Math.sin(pitch);
        double fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = Math.cos(yaw);
        double rz = Math.sin(yaw);
        double ux = fy * rz;
        double uy = fz * rx - fx * rz;
        double uz = -fy * rx;

        double forwardOffset = 0.72;
        double x = coordinate(origin, "getX") + rx * localX + ux * localY + fx * (localZ + forwardOffset);
        double y = coordinate(origin, "getY") + localY * uy + fy * (localZ + forwardOffset);
        double z = coordinate(origin, "getZ") + rz * localX + uz * localY + fz * (localZ + forwardOffset);
        boolean rotate = !displayModels || displayRotateBlocks || detailedModels;
        return newLocation(drone.world, x, y, z, rotate ? modelYaw : 0f, rotate ? modelPitch : 0f);
    }

    private void updateModel(Drone drone, Object location) {
        if (drone.modelParts.isEmpty()) return;
        try {
            // All FallingBlock parts are moved together whenever the configured
            // update interval fires, preserving their offsets and model orientation.
            drone.lastModelYaw = drone.lastYaw;
            drone.lastModelPitch = drone.lastPitch;

            for (ModelPart part : drone.modelParts) {
                double x = part.x;
                double y = part.y;
                double z = part.z;
                if (part.rotor) {
                    double angle = drone.animationTicks * 0.62 + part.phase;
                    x += Math.cos(angle) * 0.20;
                    z += Math.sin(angle) * 0.20;
                    y += Math.sin(angle * 2.0) * 0.035;
                }
                Object partLocation = modelPartLocation(drone, location, x, y, z, 0);
                call(ENTITY_API, part.entity, "teleport", new Class<?>[]{classFor(LOCATION_API)}, partLocation);
                if (part.display && part.spec.spinSpeed != 0.0) {
                    double spin = part.spec.phase + drone.animationTicks * part.spec.spinSpeed;
                    applyDisplayTransformation(part.entity, part.spec, spin);
                }
            }
            drone.lastModelLocation = cloneLocation(location);
        } catch (Throwable error) {
            logError("Не удалось переместить модель дрона #" + drone.id, error);
        }
    }

    private boolean isModelEntity(Drone drone, Object entity) {
        for (ModelPart part : drone.modelParts) if (part.entity == entity || part.entity.equals(entity)) return true;
        return false;
    }

    private void removeModel(Drone drone) {
        for (ModelPart part : new ArrayList<>(drone.modelParts)) {
            try { call(ENTITY_API, part.entity, "remove"); }
            catch (Throwable ignored) { }
        }
        drone.modelParts.clear();
    }

    /**
     * Layered engine sound played per listener: the pitch follows the drone's speed and a Doppler shift
     * is applied from the listener's point of view (higher while approaching, lower while leaving).
     */
    private void playFlightSound(Drone drone) {
        if (!sounds || !flightSounds || flightSoundVolume <= 0) return;
        drone.soundTicks++;
        if (drone.soundTicks < flightSoundIntervalTicks) return;
        int elapsed = drone.soundTicks;
        drone.soundTicks = 0;
        try {
            double dx = coordinate(drone.location, "getX");
            double dy = coordinate(drone.location, "getY");
            double dz = coordinate(drone.location, "getZ");
            double vx = 0, vy = 0, vz = 0;
            if (drone.soundLastLocation != null) {
                vx = (dx - coordinate(drone.soundLastLocation, "getX")) / elapsed;
                vy = (dy - coordinate(drone.soundLastLocation, "getY")) / elapsed;
                vz = (dz - coordinate(drone.soundLastLocation, "getZ")) / elapsed;
            }
            drone.soundLastLocation = cloneLocation(drone.location);
            double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);

            boolean fpv = drone.type == DroneType.FPV;
            String engine = fpv ? fpvEngineSound : shahedEngineSound;
            float basePitch = (fpv ? fpvEnginePitch : shahedEnginePitch)
                    * (float) (1.0 + clamp(speed * 0.25, 0.0, 0.3))
                    * (float) (1.0 + (Math.random() - 0.5) * 0.06);
            float volume = (float) (flightSoundRange / 16.0 * flightSoundVolume);

            List<?> players = (List<?>) call(WORLD_API, drone.world, "getPlayers");
            for (Object player : players) {
                Object where = call(PLAYER_API, player, "getLocation");
                double px = coordinate(where, "getX") - dx;
                double py = coordinate(where, "getY") - dy;
                double pz = coordinate(where, "getZ") - dz;
                double dist = Math.sqrt(px * px + py * py + pz * pz);
                if (dist > flightSoundRange) continue;
                double doppler = 1.0;
                if (dopplerStrength > 0.0 && dist > 2.0) {
                    // Positive "away" = the drone is moving away from this listener (blocks per tick).
                    double away = -(vx * px + vy * py + vz * pz) / dist;
                    double c = 3.0 / dopplerStrength;
                    doppler = clamp(c / (c + away), 0.6, 1.6);
                }
                playSoundTo(player, drone.location, engine, volume, (float) (basePitch * doppler));
                if (layeredSounds) {
                    if (fpv) playSoundTo(player, drone.location, "minecraft:entity.phantom.flap", volume * 0.45f, (float) (2.0 * doppler));
                    else playSoundTo(player, drone.location, "minecraft:item.elytra.flying", volume * 0.35f, (float) (0.7 * doppler));
                }
            }
        } catch (Throwable error) {
            warnSoundOnce("flight", error);
        }
    }

    private void playSoundTo(Object player, Object location, String soundName, float volume, float pitch) {
        String key = soundKey(soundName);
        try {
            Method method = classFor(PLAYER_API).getMethod("playSound",
                    classFor(LOCATION_API), String.class, float.class, float.class);
            method.invoke(player, location, key, volume, Math.max(0.5f, Math.min(2.0f, pitch)));
        } catch (Throwable error) {
            warnSoundOnce(key, error);
        }
    }

    /** Runs a task after the given number of ticks; runs immediately if scheduling is unavailable. */
    private void later(long ticks, Runnable runnable) {
        if (ticks <= 0) { runnable.run(); return; }
        try {
            Object scheduler = classFor("org.bukkit.Bukkit").getMethod("getScheduler").invoke(null);
            classFor("org.bukkit.scheduler.BukkitScheduler")
                    .getMethod("runTaskLater", classFor("org.bukkit.plugin.Plugin"), Runnable.class, long.class)
                    .invoke(scheduler, this, runnable, ticks);
        } catch (Throwable error) {
            runnable.run();
        }
    }

    private void launchEffects(Drone drone) {
        if (sounds) playLaunchSounds(drone);
        if (particles) {
            try {
                double[] f = directionFromHeading(drone.lastYaw, drone.lastPitch);
                boolean shahed = drone.type == DroneType.SHAHED;
                Object rear = newLocation(drone.world,
                        coordinate(drone.location, "getX") - f[0] * (shahed ? 1.2 : 0.5),
                        coordinate(drone.location, "getY") - f[1] * (shahed ? 1.2 : 0.5),
                        coordinate(drone.location, "getZ") - f[2] * (shahed ? 1.2 : 0.5), 0f, 0f);
                if (shahed) {
                    spawnParticleArea(drone.world, "CLOUD", rear, 30, 0.5, 0.35, 0.5, 0.06);
                    spawnParticleArea(drone.world, "FLAME", rear, 26, 0.35, 0.25, 0.35, 0.08);
                    spawnParticleArea(drone.world, "LARGE_SMOKE", rear, 12, 0.5, 0.3, 0.5, 0.02);
                } else {
                    spawnParticleArea(drone.world, "ELECTRIC_SPARK", rear, 14, 0.3, 0.2, 0.3, 0.1);
                    spawnParticleArea(drone.world, "CLOUD", rear, 6, 0.25, 0.15, 0.25, 0.03);
                }
            } catch (Throwable ignored) { }
            trail(drone);
        }
    }

    private void playLaunchSounds(Drone drone) {
        Object world = drone.world;
        Object at = cloneLocation(drone.location);
        if (!layeredSounds) {
            playSound(world, at, "ENTITY_FIREWORK_ROCKET_LAUNCH", 1.0f, drone.type == DroneType.FPV ? 1.6f : 0.7f);
            return;
        }
        if (drone.type == DroneType.SHAHED) {
            // Rocket-assisted launch: booster ignition, push, then the engine catching.
            playSound(world, at, "minecraft:entity.firework_rocket.launch", 3.0f, 0.55f);
            playSound(world, at, "minecraft:item.firecharge.use", 2.0f, 0.5f);
            playSound(world, at, "minecraft:entity.generic.explode", 1.2f, 1.9f);
            later(4, () -> playSound(world, at, "minecraft:entity.blaze.shoot", 2.0f, 0.6f));
            later(8, () -> playSound(world, at, shahedEngineSound, 3.0f, 0.5f));
        } else {
            // Arming beeps, then spin-up.
            playSound(world, at, "minecraft:block.note_block.bit", 1.5f, 1.7f);
            later(3, () -> playSound(world, at, "minecraft:block.note_block.bit", 1.5f, 2.0f));
            later(7, () -> playSound(world, at, "minecraft:entity.firework_rocket.launch", 1.5f, 1.9f));
            later(9, () -> playSound(world, at, fpvEngineSound, 2.0f, 2.0f));
        }
    }

    private void playExplosionSounds(Object world, Object center, DroneType type) {
        if (!layeredSounds) {
            playSound(world, center, "ENTITY_GENERIC_EXPLODE", 2.0f, 0.85f);
            return;
        }
        boolean big = type == DroneType.SHAHED;
        playSound(world, center, "minecraft:entity.generic.explode", 4.0f, big ? 0.6f : 0.85f);
        playSound(world, center, "minecraft:entity.dragon_fireball.explode", 3.0f, big ? 0.7f : 1.0f);
        playSound(world, center, "minecraft:entity.firework_rocket.blast", 3.0f, 0.55f);
        later(2, () -> playSound(world, center, "minecraft:entity.generic.explode", 3.0f, 0.5f));
        later(6, () -> playSound(world, center, "minecraft:block.gravel.break", 2.0f, 0.7f));
        later(9, () -> playSound(world, center, "minecraft:block.stone.break", 2.0f, 0.6f));
        later(12, () -> playSound(world, center, "minecraft:entity.lightning_bolt.thunder", 4.0f, 1.6f));
        if (big) later(18, () -> playSound(world, center, "minecraft:block.fire.extinguish", 1.5f, 0.6f));
    }

    /** Exhaust plume at the rear of the model instead of at the drone's centre. */
    private void trail(Drone drone) {
        if (!particles) return;
        try {
            boolean shahed = drone.type == DroneType.SHAHED;
            double[] f = directionFromHeading(drone.lastYaw, drone.lastPitch);
            double back = shahed ? 1.3 : 0.55;
            Object exhaust = newLocation(drone.world,
                    coordinate(drone.location, "getX") - f[0] * back,
                    coordinate(drone.location, "getY") - f[1] * back,
                    coordinate(drone.location, "getZ") - f[2] * back, 0f, 0f);
            if (shahed) {
                spawnParticleArea(drone.world, "SMOKE", exhaust, 2, 0.06, 0.06, 0.06, 0.01);
                spawnParticleArea(drone.world, "SMALL_FLAME", exhaust, 1, 0.04, 0.04, 0.04, 0.01);
                if ((drone.animationTicks & 1) == 0) spawnParticleArea(drone.world, "LARGE_SMOKE", exhaust, 1, 0.1, 0.1, 0.1, 0.005);
                if (drone.animationTicks % 4 == 0) spawnParticleArea(drone.world, "CLOUD", exhaust, 1, 0.08, 0.08, 0.08, 0.0);
            } else {
                spawnParticleArea(drone.world, "ELECTRIC_SPARK", exhaust, 1, 0.12, 0.05, 0.12, 0.02);
                if ((drone.animationTicks & 1) == 0) spawnParticleArea(drone.world, "SMOKE", exhaust, 1, 0.05, 0.05, 0.05, 0.005);
            }
        } catch (Throwable ignored) { }
    }

    private void spawnParticle(Object world, String particleName, Object location, int count) {
        try {
            Object particle = particleValue(particleName);
            call(WORLD_API, world, "spawnParticle",
                    new Class<?>[]{classFor("org.bukkit.Particle"), classFor(LOCATION_API), int.class},
                    particle, location, count);
        } catch (Throwable ignored) { }
    }

    private void playSound(Object world, Object location, String soundName, float volume, float pitch) {
        String key = soundKey(soundName);
        try {
            // Paper exposes a string-key overload. It avoids the 1.21.11 Sound interface/enum mismatch.
            Method stringOverload = classFor(WORLD_API).getMethod(
                    "playSound", classFor(LOCATION_API), String.class, float.class, float.class);
            stringOverload.invoke(world, location, key, volume, pitch);
            return;
        } catch (NoSuchMethodException ignored) {
            // Older Bukkit/CraftBukkit builds may only expose the Sound overload.
        } catch (Throwable error) {
            warnSoundOnce(key, error);
            return;
        }

        try {
            Class<?> soundClass = classFor("org.bukkit.Sound");
            String constant = soundConstant(soundName);
            Object sound;
            if (soundClass.isEnum()) {
                @SuppressWarnings({"rawtypes", "unchecked"})
                Object enumSound = Enum.valueOf((Class<? extends Enum>) soundClass, constant);
                sound = enumSound;
            } else {
                // Paper 1.21.11 exposes Sound as an interface with public constants.
                sound = soundClass.getField(constant).get(null);
            }
            Method soundOverload = classFor(WORLD_API).getMethod(
                    "playSound", classFor(LOCATION_API), soundClass, float.class, float.class);
            soundOverload.invoke(world, location, sound, volume, pitch);
        } catch (Throwable error) {
            warnSoundOnce(key, error);
        }
    }

    private void warnSoundOnce(String sound, Throwable error) {
        if (!warnedSounds.add(sound)) return;
        logError("Не удалось воспроизвести звук " + sound + ". Проверь имя звука и API сервера", error);
    }

    private static String soundKey(String soundName) {
        String value = soundName == null ? "" : soundName.trim();
        if (value.isEmpty()) return "minecraft:entity.bee.loop";
        if (value.contains(":")) return value.toLowerCase(Locale.ROOT);
        if (value.contains(".")) return "minecraft:" + value.toLowerCase(Locale.ROOT);
        // Most Bukkit constants map directly, with a few multi-word path segments
        // that retain underscores in Minecraft's resource keys.
        return switch (value.toUpperCase(Locale.ROOT)) {
            case "ENTITY_FIREWORK_ROCKET_LAUNCH" -> "minecraft:entity.firework_rocket.launch";
            case "ENTITY_GENERIC_EXPLODE" -> "minecraft:entity.generic.explode";
            default -> "minecraft:" + value.toLowerCase(Locale.ROOT).replace('_', '.');
        };
    }

    private static String soundConstant(String soundName) {
        String value = soundName == null ? "" : soundName.trim();
        int colon = value.indexOf(':');
        if (colon >= 0) value = value.substring(colon + 1);
        return value.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------------
    // Commands: administration and settings
    // ---------------------------------------------------------------------

    private void detonateCommand(CommandSender sender, String[] args) throws Exception {
        if (args.length != 2) {
            message(sender, "&eИспользование: /skyops detonate <id>");
            return;
        }
        Drone drone = getDroneFromArgs(sender, args[1]);
        if (drone == null) return;
        if (!ownsOrAdmin(sender, drone)) return;
        detonate(drone, drone.location, "ручной подрыв оператором");
    }

    private void cancelCommand(CommandSender sender, String[] args) throws Exception {
        if (args.length != 2) {
            message(sender, "&eИспользование: /skyops cancel <id|all>");
            return;
        }
        if (args[1].equalsIgnoreCase("all")) {
            if (!requireAdmin(sender)) return;
            for (Drone drone : new ArrayList<>(drones.values())) cancelDrone(drone, "отменён администратором", false);
            message(sender, "&aВсе дроны удалены.");
            return;
        }
        Drone drone = getDroneFromArgs(sender, args[1]);
        if (drone == null) return;
        if (!ownsOrAdmin(sender, drone)) return;
        cancelDrone(drone, "отменён оператором", true);
        message(sender, "&aДрон удалён без подрыва.");
    }

    private Drone getDroneFromArgs(CommandSender sender, String rawId) {
        Integer id = parseInteger(rawId);
        Drone drone = id == null ? null : drones.get(id);
        if (drone == null) message(sender, "&cАктивный дрон с таким ID не найден.");
        return drone;
    }

    private boolean ownsOrAdmin(CommandSender sender, Drone drone) throws Exception {
        if (hasPermission(sender, "skyops.admin")) return true;
        if (isPlayer(sender) && uuid(sender).equals(drone.owner)) return true;
        message(sender, "&cУ тебя нет прав на управление этим дроном.");
        return false;
    }

    private void listDrones(CommandSender sender) throws Exception {
        if (drones.isEmpty()) {
            message(sender, "&7Активных дронов нет.");
            return;
        }
        message(sender, "&2&m------------- &aSkyOps &2&m-------------");
        drones.values().stream().sorted(Comparator.comparingInt(d -> d.id)).forEach(drone -> {
            String state = drone.pilot != null ? "ручное управление" : (drone.type == DroneType.FPV ? "ожидание" : "автопилот");
            message(sender, "&e#" + drone.id + " &f" + drone.label() + " &7| " + state + " | владелец: " + drone.ownerName);
        });
    }

    private void status(CommandSender sender) {
        message(sender, "&2&m------------- &aSkyOps &2&m-------------");
        message(sender, "&7Активные дроны: &f" + drones.size() + "&7/&f" + maxActiveDrones);
        message(sender, "&7FPV: скорость &f" + fmt(fpvSpeed) + "&7, дальность &f" + fmt(fpvRange) + "&7, мощность &f" + fmt(fpvPower));
        message(sender, "&7Shahed: скорость &f" + fmt(shahedSpeed) + "&7 блок/тик, дальность &f" + fmt(shahedRange) + "&7, мощность &f" + fmt(shahedPower));
        message(sender, "&7Урон: " + state(damage) + " &7| Разрушение блоков: " + state(destroyBlocks));
        message(sender, "&7Подрыв при касании: " + state(fuseOnImpact));
        message(sender, "&7Частицы: " + state(particles) + " &7| Звуки: " + state(sounds) + " &7| Звуки полёта: " + state(flightSounds));
        message(sender, "&7Ручная скорость: FPV &f" + fmt(fpvSpeed) + " &7| Shahed &f" + fmt(shahedManualFlySpeed));
        message(sender, "&7Разворот Shahed: &f" + fmt(shahedTurnDegreesPerTick) + "°/тик &7| Обновление: Shahed &f" + shahedUpdateIntervalTicks + " &7т., модель &f" + modelUpdateIntervalTicks + " &7т.");
        message(sender, "&7Дальность чанков: &f" + observerViewDistanceChunks + " &7| Отступ камеры: &f" + fmt(observerCameraDistance) + " блоков");
        message(sender, "&7Режимы по умолчанию: FPV &f" + fpvDefaultControlMode.displayName + " &7| Shahed &f" + shahedDefaultControlMode.displayName);
        message(sender, "&7Сущность модели: &f" + (displayModels ? "BLOCK_DISPLAY" : "FALLING_BLOCK") + " &7(tuning.yml) | Модели: " + state(modelsEnabled) + " &7| Громкость: &f" + fmt(flightSoundVolume));
    }

    private void settings(CommandSender sender) throws Exception {
        if (!requireAdmin(sender)) return;
        status(sender);
        message(sender, "&e/skyops speed <fpv|shahed> <значение>");
        message(sender, "&e/skyops manualspeed <fpv|shahed> <0.05-1.0>");
        message(sender, "&e/skyops mode <fpv|shahed> <free|precise> &7— режим по умолчанию");
        message(sender, "&e/skyops control <id> [free|precise] &7— подключиться с выбранным режимом");
        message(sender, "&e/skyops power <fpv|shahed> <значение>");
        message(sender, "&e/skyops range <fpv|shahed> <значение>");
        message(sender, "&e/skyops blockradius <fpv|shahed> <0-12>");
        message(sender, "&e/skyops blocks <on|off> &7| &e/skyops damage <on|off> &7| &e/skyops effects <on|off>");
        message(sender, "&e/skyops sounds <on|off> &7| &e/skyops flightsounds <on|off> &7| &e/skyops models <on|off>");
        message(sender, "&e/skyops flightvolume <0-2> &7| &e/skyops fuse <on|off>");
        message(sender, "&e/skyops maxactive <1-10> &7| &e/skyops observerdistance <2-64> &7| &e/skyops viewdistance <2-32> &7| &e/skyops reload");
    }

    private void setNumeric(CommandSender sender, String[] args, String kind) throws Exception {
        if (!requireAdmin(sender)) return;
        if (args.length != 3 || (!args[1].equalsIgnoreCase("fpv") && !args[1].equalsIgnoreCase("shahed"))) {
            message(sender, "&eИспользование: /skyops " + kind + " <fpv|shahed> <значение>");
            return;
        }
        Double value = parseDouble(args[2]);
        if (value == null || !Double.isFinite(value)) {
            message(sender, "&cУкажи корректное число.");
            return;
        }
        boolean fpv = args[1].equalsIgnoreCase("fpv");
        String key = (fpv ? "fpv." : "shahed.");
        switch (kind) {
            case "speed" -> {
                double min = fpv ? 0.05 : 0.1;
                double max = fpv ? 1.0 : 2.0;
                if (value < min || value > max) { message(sender, "&cДопустимый диапазон: " + min + "–" + max); return; }
                if (fpv) {
                    fpvSpeed = value;
                    configSet("fpv.manual-fly-speed", value);
                    updatePilotSpeed();
                } else {
                    shahedSpeed = value;
                }
                configSet(key + "speed", value);
            }
            case "manualspeed" -> {
                if (value < 0.05 || value > 1.0) { message(sender, "&cСкорость ручного управления должна быть от 0.05 до 1.0."); return; }
                if (fpv) fpvSpeed = value; else shahedManualFlySpeed = value;
                configSet(fpv ? "fpv.manual-fly-speed" : "shahed.manual-fly-speed", value);
                updatePilotSpeed();
            }
            case "power" -> {
                if (value < 0 || value > 12) { message(sender, "&cМощность должна быть от 0 до 12."); return; }
                if (fpv) fpvPower = value; else shahedPower = value;
                configSet(key + "explosion-power", value);
            }
            case "range" -> {
                if (value < 10 || value > 2000) { message(sender, "&cДальность должна быть от 10 до 2000 блоков."); return; }
                if (fpv) fpvRange = value; else shahedRange = value;
                configSet(key + "max-range", value);
            }
            case "blockradius" -> {
                if (value < 0 || value > 12 || value != Math.floor(value)) { message(sender, "&cРадиус блоков должен быть целым числом от 0 до 12."); return; }
                if (fpv) fpvBlockRadius = value.intValue(); else shahedBlockRadius = value.intValue();
                configSet(key + "block-radius", value.intValue());
            }
        }
        invokeJavaPlugin("saveConfig");
        message(sender, "&aНастройка &f" + kind + " &aдля " + args[1].toUpperCase(Locale.ROOT) + " установлена: &f" + fmt(value));
    }

    private void setControlMode(CommandSender sender, String[] args) throws Exception {
        if (!requireUse(sender)) return;
        if (args.length != 3) {
            message(sender, "&eИспользование: /skyops mode <fpv|shahed|id> <free|precise>");
            return;
        }
        ControlMode mode = parseControlMode(args[2]);
        if (mode == null) {
            message(sender, "&cРежим должен быть free или precise.");
            return;
        }

        if (args[1].equalsIgnoreCase("fpv") || args[1].equalsIgnoreCase("shahed")) {
            if (!requireAdmin(sender)) return;
            boolean fpv = args[1].equalsIgnoreCase("fpv");
            if (fpv) {
                fpvDefaultControlMode = mode;
                configSet("control.fpv-default-mode", mode.configName);
            } else {
                shahedDefaultControlMode = mode;
                configSet("control.shahed-default-mode", mode.configName);
            }
            for (Drone drone : drones.values()) {
                if ((fpv && drone.type == DroneType.FPV) || (!fpv && drone.type == DroneType.SHAHED)) {
                    drone.controlMode = mode;
                }
            }
            updatePilotSpeed();
            invokeJavaPlugin("saveConfig");
            message(sender, "&aРежим по умолчанию для " + (fpv ? "FPV" : "Shahed") + ": &f" + mode.displayName);
            return;
        }

        Integer id = parseInteger(args[1]);
        Drone drone = id == null ? null : drones.get(id);
        if (drone == null) {
            message(sender, "&cУкажи fpv, shahed или ID активного дрона.");
            return;
        }
        if (!ownsOrAdmin(sender, drone)) return;
        drone.controlMode = mode;
        updatePilotSpeed();
        message(sender, "&aРежим " + drone.label() + " #" + drone.id + " изменён на &f" + mode.displayName);
    }

    private static ControlMode parseControlMode(String raw) {
        if (raw == null) return null;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "free", "свободный", "svobodny" -> ControlMode.FREE;
            case "precise", "точный", "tochny" -> ControlMode.PRECISE;
            default -> null;
        };
    }

    private double effectiveManualSpeed(Drone drone) {
        double base = drone.type == DroneType.FPV ? fpvSpeed : shahedManualFlySpeed;
        double multiplier = drone.controlMode == ControlMode.FREE ? freeModeSpeedMultiplier : 1.0;
        return clamp(base * multiplier, 0.05, 1.0);
    }

    private void setToggle(CommandSender sender, String[] args, String kind) throws Exception {
        if (!requireAdmin(sender)) return;
        if (args.length != 2 || (!args[1].equalsIgnoreCase("on") && !args[1].equalsIgnoreCase("off"))) {
            message(sender, "&eИспользование: /skyops " + kind + " <on|off>");
            return;
        }
        boolean value = args[1].equalsIgnoreCase("on");
        switch (kind) {
            case "blocks" -> { destroyBlocks = value; configSet("explosion.destroy-blocks", value); }
            case "damage" -> { damage = value; configSet("explosion.damage", value); }
            case "effects" -> {
                particles = value;
                sounds = value;
                configSet("effects.particles", value);
                configSet("effects.sounds", value);
            }
            case "sounds" -> { sounds = value; configSet("effects.sounds", value); }
            case "flightsounds" -> { flightSounds = value; configSet("effects.flight-sounds", value); }
            case "models" -> {
                modelsEnabled = value;
                configSet("models.enabled", value);
                for (Drone drone : drones.values()) {
                    if (!value) removeModel(drone);
                    else if (drone.modelParts.isEmpty()) {
                        String displayName = drone.type == DroneType.FPV ? "§bFPV #" + drone.id : "§6Shahed #" + drone.id;
                        spawnModel(drone, displayName);
                    }
                }
            }
            case "fuse" -> { fuseOnImpact = value; configSet("explosion.detonate-on-impact", value); }
        }
        invokeJavaPlugin("saveConfig");
        message(sender, "&a" + kind + ": " + state(value));
    }

    private void setFlightVolume(CommandSender sender, String[] args) throws Exception {
        if (!requireAdmin(sender)) return;
        if (args.length != 2) { message(sender, "&eИспользование: /skyops flightvolume <0-2>"); return; }
        Double value = parseDouble(args[1]);
        if (value == null || !Double.isFinite(value) || value < 0 || value > 2) {
            message(sender, "&cГромкость должна быть от 0 до 2.");
            return;
        }
        flightSoundVolume = value.floatValue();
        configSet("effects.flight-volume", flightSoundVolume);
        invokeJavaPlugin("saveConfig");
        message(sender, "&aГромкость звука полёта: &f" + fmt(flightSoundVolume));
    }

    private void setObserverCameraDistance(CommandSender sender, String[] args) throws Exception {
        if (!requireAdmin(sender)) return;
        if (args.length != 2) {
            message(sender, "&eИспользование: /skyops observerdistance <2-64>");
            return;
        }
        Double value = parseDouble(args[1]);
        if (value == null || !Double.isFinite(value) || value < 2.0 || value > 64.0) {
            message(sender, "&cОтступ камеры должен быть от 2 до 64 блоков.");
            return;
        }
        observerCameraDistance = value;
        configSet("observation.camera-distance-blocks", value);
        invokeJavaPlugin("saveConfig");
        message(sender, "&aОтступ камеры наблюдения: &f" + fmt(value) + " блоков.");
    }

    private void setObserverViewDistance(CommandSender sender, String[] args) throws Exception {
        if (!requireAdmin(sender)) return;
        if (args.length != 2) {
            message(sender, "&eИспользование: /skyops viewdistance <2-32>");
            return;
        }
        Integer value = parseInteger(args[1]);
        if (value == null || value < 2 || value > 32) {
            message(sender, "&cУкажи дальность от 2 до 32 чанков.");
            return;
        }
        observerViewDistanceChunks = value;
        configSet("observation.view-distance-chunks", value);
        invokeJavaPlugin("saveConfig");

        int applied = 0;
        int unsupported = 0;
        for (Session session : sessions.values()) {
            if (session.pilot) continue;
            Object observer = getPlayer(session.playerId);
            if (observer == null) continue;
            if (setPlayerViewDistance(observer, value)) {
                session.viewDistanceChanged = true;
                applied++;
            } else {
                unsupported++;
            }
        }
        message(sender, "&aДальность наблюдения установлена: &f" + value + " чанков.");
        if (applied > 0) message(sender, "&7Обновлено наблюдателей: &f" + applied + "&7.");
        if (unsupported > 0) message(sender, "&eНекоторые серверы не поддерживают индивидуальную дальность чанков.");
        message(sender, "&7Для новых наблюдений значение применится автоматически.");
    }

    private Integer getPlayerViewDistance(Object player) {
        try {
            Object value = classFor(PLAYER_API).getMethod("getViewDistance").invoke(player);
            return value instanceof Number number ? number.intValue() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean setPlayerViewDistance(Object player, int viewDistance) {
        try {
            classFor(PLAYER_API).getMethod("setViewDistance", int.class).invoke(player, viewDistance);
            return true;
        } catch (Throwable ignored) {
            // Paper exposes per-player view distance; plain Spigot may not.
            return false;
        }
    }

    private void setMaxActive(CommandSender sender, String[] args) throws Exception {
        if (!requireAdmin(sender)) return;
        if (args.length != 2) { message(sender, "&eИспользование: /skyops maxactive <1-10>"); return; }
        Integer value = parseInteger(args[1]);
        if (value == null || value < 1 || value > 10) { message(sender, "&cУкажи число от 1 до 10."); return; }
        maxActiveDrones = value;
        configSet("general.max-active-drones", value);
        invokeJavaPlugin("saveConfig");
        message(sender, "&aМаксимум активных дронов: &f" + value);
    }

    private void reloadSettings(CommandSender sender) throws Exception {
        if (!requireAdmin(sender)) return;
        invokeJavaPlugin("reloadConfig");
        loadSettings();
        message(sender, "&aНастройки SkyOps перезагружены из config.yml и tuning.yml.");
    }

    private void sendHelp(CommandSender sender) {
        message(sender, "&2&m------------- &a&lSkyOps &2&m-------------");
        message(sender, "&e/skyops fpv &7— запустить FPV и войти в режим пилота");
        message(sender, "&e/skyops shahed <игрок|x y z> &7— запуск на зафиксированные координаты");
        message(sender, "&e/skyops observe <id> &7— наблюдать за дроном");
        message(sender, "&e/skyops observerdistance <2-64> &7— отодвинуть камеру наблюдения от дрона");
        message(sender, "&e/skyops viewdistance <2-32> &7— дальность чанков в режиме наблюдения (Paper)");
        message(sender, "&e/skyops control <id> &7— взять FPV или Shahed под ручное управление");
        message(sender, "&e/skyops return &7— выйти из режима пилота/наблюдения");
        message(sender, "&e/skyops detonate <id> &7— подорвать свой дрон");
        message(sender, "&e/skyops cancel <id|all> &7— удалить дрон без взрыва");
        message(sender, "&e/skyops list &7— список активных дронов");
        message(sender, "&e/skyops status &7— текущие настройки");
        message(sender, "&e/skyops fuse <on|off> &7— подрыв при касании");
        message(sender, "&e/skyops sounds <on|off> &7— включить/отключить все звуки");
        message(sender, "&e/skyops flightsounds <on|off> &7— звуки двигателей в полёте");
        message(sender, "&e/skyops models <on|off> &7— визуальные модели дронов");
        message(sender, "&e/skyops flightvolume <0-2> &7— громкость звука полёта");
        message(sender, "&e/skyops manualspeed <fpv|shahed> <0.05-1.0> &7— скорость точного режима");
        message(sender, "&e/skyops mode <fpv|shahed> <free|precise> &7— выбрать режим управления");
        message(sender, "&7Shahed обновляется каждые &f" + shahedUpdateIntervalTicks + " &7т., модели &f" + modelUpdateIntervalTicks + " &7т. Тонкая настройка: &etuning.yml");
        message(sender, "&7Команды настроек доступны операторам: &e/skyops settings");
        message(sender, "&2&m--------------------------------------------");
    }

    // ---------------------------------------------------------------------
    // Settings loading and persistence
    // ---------------------------------------------------------------------

    /** Separate, auto-created plugins/SkyOps/tuning.yml with movement, model, sound and explosion tuning. */
    private void loadTuning() {
        try {
            File file = new File(getDataFolder(), TUNING_FILE);
            if (!file.exists()) saveResource(TUNING_FILE, false);
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
            if (yaml.getInt("tuning-version", 1) < TUNING_VERSION) {
                File backup = new File(getDataFolder(), "tuning.old.yml");
                if (backup.exists()) backup.delete();
                if (file.renameTo(backup)) {
                    saveResource(TUNING_FILE, false);
                    yaml = YamlConfiguration.loadConfiguration(file);
                    log("tuning.yml обновлён до версии " + TUNING_VERSION + ". Прежний файл сохранён как tuning.old.yml");
                }
            }
            shahedUpdateIntervalTicks = clamp(yaml.getInt("movement.shahed-update-interval-ticks", 1), 1, 100);
            modelUpdateIntervalTicks = clamp(yaml.getInt("movement.model-update-interval-ticks", 1), 1, 100);
            displayModels = !"FALLING_BLOCK".equalsIgnoreCase(yaml.getString("model.entity-type", "BLOCK_DISPLAY"));
            displayTeleportDuration = clamp(yaml.getInt("model.teleport-duration-ticks", -1), -1, 59);
            displayBlockScale = clamp(yaml.getDouble("model.block-scale", 1.0), 0.1, 2.0);
            displayViewRange = clamp(yaml.getDouble("model.view-range", 2.0), 0.1, 10.0);
            displayRotateBlocks = yaml.getBoolean("model.rotate-blocks", true);
            detailedModels = yaml.getBoolean("model.detailed", true);
            shahedEngineMaterial = validMaterial(yaml.getString("model.shahed-engine", "POLISHED_BLACKSTONE").toUpperCase(Locale.ROOT), "POLISHED_BLACKSTONE");
            shahedPropMaterial = validMaterial(yaml.getString("model.shahed-propeller", "BLACK_CONCRETE").toUpperCase(Locale.ROOT), "BLACK_CONCRETE");
            fpvLensMaterial = validMaterial(yaml.getString("model.fpv-lens", "CYAN_STAINED_GLASS").toUpperCase(Locale.ROOT), "CYAN_STAINED_GLASS");

            layeredSounds = yaml.getBoolean("sound.layered", true);
            dopplerStrength = clamp(yaml.getDouble("sound.doppler-strength", 1.0), 0.0, 3.0);
            flightSoundRange = clamp(yaml.getDouble("sound.flight-range-blocks", 64.0), 8.0, 160.0);
            fpvEngineSound = yaml.getString("sound.fpv-engine", "minecraft:entity.bee.loop");
            fpvEnginePitch = (float) clamp(yaml.getDouble("sound.fpv-engine-pitch", 1.9), 0.5, 2.0);
            shahedEngineSound = yaml.getString("sound.shahed-engine", "minecraft:entity.bee.loop_aggressive");
            shahedEnginePitch = (float) clamp(yaml.getDouble("sound.shahed-engine-pitch", 0.55), 0.5, 2.0);
            explosionQuality = clamp(yaml.getDouble("explosion.quality", 1.0), 0.1, 3.0);
        } catch (Throwable error) {
            logError("Не удалось прочитать " + TUNING_FILE + ", использую значения по умолчанию", error);
        }
    }

    private void loadSettings() throws Exception {
        loadTuning();
        fpvSpeed = clamp(configDouble("fpv.manual-fly-speed", configDouble("fpv.speed", 0.16)), 0.05, 1.0);
        shahedSpeed = clamp(configDouble("shahed.speed", 0.62), 0.1, 2.0);
        shahedManualFlySpeed = clamp(configDouble("shahed.manual-fly-speed", 0.14), 0.05, 1.0);
        shahedTurnDegreesPerTick = clamp(configDouble("shahed.turn-degrees-per-tick", 8.0), 1.0, 45.0);
        observerViewDistanceChunks = clamp(configInt("observation.view-distance-chunks", 16), 2, 32);
        observerCameraDistance = clamp(configDouble("observation.camera-distance-blocks", 3.2), 2.0, 64.0);
        freeModeSpeedMultiplier = clamp(configDouble("control.free-speed-multiplier", 2.0), 1.0, 4.0);
        fpvDefaultControlMode = parseControlMode(configString("control.fpv-default-mode", "PRECISE"));
        if (fpvDefaultControlMode == null) fpvDefaultControlMode = ControlMode.PRECISE;
        shahedDefaultControlMode = parseControlMode(configString("control.shahed-default-mode", "PRECISE"));
        if (shahedDefaultControlMode == null) shahedDefaultControlMode = ControlMode.PRECISE;
        fpvPower = clamp(configDouble("fpv.explosion-power", 2.5), 0.0, 12.0);
        shahedPower = clamp(configDouble("shahed.explosion-power", 4.0), 0.0, 12.0);
        fpvRange = clamp(configDouble("fpv.max-range", 140.0), 10.0, 2000.0);
        shahedRange = clamp(configDouble("shahed.max-range", 360.0), 10.0, 2000.0);
        fpvBlockRadius = clamp(configInt("fpv.block-radius", 2), 0, 12);
        shahedBlockRadius = clamp(configInt("shahed.block-radius", 4), 0, 12);
        maxActiveDrones = clamp(configInt("general.max-active-drones", 4), 1, 10);
        cooldownSeconds = clamp(configInt("general.cooldown-seconds", 5), 0, 60);
        blocksPerTick = clamp(configInt("block-destruction.blocks-per-tick", 180), 10, 1000);
        damage = configBoolean("explosion.damage", true);
        destroyBlocks = configBoolean("explosion.destroy-blocks", false);
        particles = configBoolean("effects.particles", true);
        sounds = configBoolean("effects.sounds", true);
        flightSounds = configBoolean("effects.flight-sounds", true);
        flightSoundVolume = (float) clamp(configDouble("effects.flight-volume", 1.0), 0.0, 2.0);
        flightSoundIntervalTicks = clamp(configInt("effects.flight-interval-ticks", 10), 4, 100);
        modelsEnabled = configBoolean("models.enabled", true);
        fpvBodyMaterial = validMaterial(configString("models.fpv-body", "BLACK_CONCRETE"), "BLACK_CONCRETE");
        fpvDetailMaterial = validMaterial(configString("models.fpv-detail", "LIGHT_GRAY_CONCRETE"), "LIGHT_GRAY_CONCRETE");
        fpvRotorMaterial = validMaterial(configString("models.fpv-rotor", "IRON_BLOCK"), "IRON_BLOCK");
        shahedBodyMaterial = validMaterial(configString("models.shahed-body", "GRAY_CONCRETE"), "GRAY_CONCRETE");
        shahedNoseMaterial = validMaterial(configString("models.shahed-nose", "YELLOW_CONCRETE"), "YELLOW_CONCRETE");
        shahedWingMaterial = validMaterial(configString("models.shahed-wing", "LIGHT_GRAY_CONCRETE"), "LIGHT_GRAY_CONCRETE");
        fuseOnImpact = configBoolean("explosion.detonate-on-impact", true);
    }

    private int configInt(String path, int fallback) throws Exception {
        Object result = configCall("getInt", new Class<?>[]{String.class, int.class}, path, fallback);
        return ((Number) result).intValue();
    }

    private double configDouble(String path, double fallback) throws Exception {
        Object result = configCall("getDouble", new Class<?>[]{String.class, double.class}, path, fallback);
        return ((Number) result).doubleValue();
    }

    private boolean configBoolean(String path, boolean fallback) throws Exception {
        return (Boolean) configCall("getBoolean", new Class<?>[]{String.class, boolean.class}, path, fallback);
    }

    private String configString(String path, String fallback) throws Exception {
        Object result = configCall("getString", new Class<?>[]{String.class, String.class}, path, fallback);
        return result == null ? fallback : String.valueOf(result).toUpperCase(Locale.ROOT);
    }

    private String validMaterial(String value, String fallback) {
        try {
            Object material = enumValue("org.bukkit.Material", value);
            if ((Boolean) call("org.bukkit.Material", material, "isBlock")) return value;
        } catch (Throwable ignored) { }
        log("Материал модели '" + value + "' не является блоком или не существует; использую " + fallback);
        return fallback;
    }

    private void configSet(String path, Object value) throws Exception {
        configCall("set", new Class<?>[]{String.class, Object.class}, path, value);
    }

    private Object configCall(String method, Class<?>[] params, Object... args) throws Exception {
        Object config = JavaPlugin.class.getMethod("getConfig").invoke(this);
        return classFor(CONFIG_API).getMethod(method, params).invoke(config, args);
    }

    // ---------------------------------------------------------------------
    // Reflection helpers - avoid direct links to version-sensitive methods
    // ---------------------------------------------------------------------

    private Object scheduleRepeating(Runnable runnable, long delay, long period) throws Exception {
        Object scheduler = classFor("org.bukkit.Bukkit").getMethod("getScheduler").invoke(null);
        Object task = classFor("org.bukkit.scheduler.BukkitScheduler")
                .getMethod("runTaskTimer", classFor("org.bukkit.plugin.Plugin"), Runnable.class, long.class, long.class)
                .invoke(scheduler, this, runnable, delay, period);
        runnableTasks.put(runnable, task);
        return task;
    }

    private void cancelTask(Object task) {
        if (task == null) return;
        try { call("org.bukkit.scheduler.BukkitTask", task, "cancel"); }
        catch (Throwable ignored) { }
        blockTasks.remove(task);
    }

    private void invokeJavaPlugin(String method) throws Exception {
        JavaPlugin.class.getMethod(method).invoke(this);
    }

    private void log(String text) {
        try {
            Logger logger = (Logger) JavaPlugin.class.getMethod("getLogger").invoke(this);
            logger.info(text);
        } catch (Throwable ignored) { }
    }

    private void logError(String text, Throwable error) {
        try {
            Logger logger = (Logger) JavaPlugin.class.getMethod("getLogger").invoke(this);
            logger.severe(text + ": " + rootMessage(error));
            error.printStackTrace();
        } catch (Throwable ignored) { }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return String.valueOf(current.getMessage());
    }

    private static Class<?> classFor(String name) throws ClassNotFoundException { return Class.forName(name); }

    private static Object call(String apiClass, Object receiver, String method) throws Exception {
        return classFor(apiClass).getMethod(method).invoke(receiver);
    }

    private static Object call(String apiClass, Object receiver, String method, Class<?>[] parameterTypes, Object... args) throws Exception {
        return classFor(apiClass).getMethod(method, parameterTypes).invoke(receiver, args);
    }

    private static Object enumValue(String enumClass, String name) throws Exception {
        @SuppressWarnings({"rawtypes", "unchecked"})
        Object result = Enum.valueOf((Class<? extends Enum>) classFor(enumClass), name);
        return result;
    }

    private static Object getPlayerExact(String name) throws Exception {
        return classFor("org.bukkit.Bukkit").getMethod("getPlayerExact", String.class).invoke(null, name);
    }

    private static Object getPlayer(UUID id) throws Exception {
        return classFor("org.bukkit.Bukkit").getMethod("getPlayer", UUID.class).invoke(null, id);
    }

    private static UUID uuid(Object player) throws Exception { return (UUID) call(PLAYER_API, player, "getUniqueId"); }
    private static String playerName(Object player) throws Exception { return String.valueOf(call(PLAYER_API, player, "getName")); }

    private static boolean sameWorld(Object a, Object b) throws Exception {
        Object idA = call(WORLD_API, a, "getUID");
        Object idB = call(WORLD_API, b, "getUID");
        return idA.equals(idB);
    }

    private static Object cloneLocation(Object location) {
        try { return classFor(LOCATION_API).getMethod("clone").invoke(location); }
        catch (Throwable error) { throw new IllegalStateException("Не удалось скопировать Location", error); }
    }

    private static Object offsetLocation(Object location, double x, double y, double z) throws Exception {
        Object copy = cloneLocation(location);
        call(LOCATION_API, copy, "add", new Class<?>[]{double.class, double.class, double.class}, x, y, z);
        return copy;
    }

    private static Object newLocation(Object world, double x, double y, double z, float yaw, float pitch) throws Exception {
        Constructor<?> constructor = classFor(LOCATION_API).getConstructor(classFor(WORLD_API), double.class, double.class, double.class, float.class, float.class);
        return constructor.newInstance(world, x, y, z, yaw, pitch);
    }

    private static double coordinate(Object location, String method) throws Exception {
        return ((Number) call(LOCATION_API, location, method)).doubleValue();
    }

    private static Number number(Object object, String method) throws Exception {
        String api = classFor(PLAYER_API).isInstance(object) ? PLAYER_API : LOCATION_API;
        return (Number) call(api, object, method);
    }

    private static boolean booleanValue(Object object, String method) throws Exception {
        return (Boolean) call(PLAYER_API, object, method);
    }

    private static double distance(Object a, Object b) throws Exception {
        if (!sameWorld(call(LOCATION_API, a, "getWorld"), call(LOCATION_API, b, "getWorld"))) return Double.MAX_VALUE;
        return Math.sqrt(sq(coordinate(a, "getX") - coordinate(b, "getX"))
                + sq(coordinate(a, "getY") - coordinate(b, "getY"))
                + sq(coordinate(a, "getZ") - coordinate(b, "getZ")));
    }

    private static double[] directionFromLocation(Object location) throws Exception {
        double yaw = Math.toRadians(number(location, "getYaw").doubleValue());
        double pitch = Math.toRadians(number(location, "getPitch").doubleValue());
        return new double[]{-Math.sin(yaw) * Math.cos(pitch), -Math.sin(pitch), Math.cos(yaw) * Math.cos(pitch)};
    }

    private static double[] directionFromHeading(float yawDegrees, float pitchDegrees) {
        double yaw = Math.toRadians(yawDegrees);
        double pitch = Math.toRadians(pitchDegrees);
        return new double[]{-Math.sin(yaw) * Math.cos(pitch), -Math.sin(pitch), Math.cos(yaw) * Math.cos(pitch)};
    }

    private static float angleDifference(float a, float b) {
        return Math.abs(((b - a + 540.0f) % 360.0f) - 180.0f);
    }

    private static float approachAngle(float current, float target, float maxStep) {
        float difference = ((target - current + 540.0f) % 360.0f) - 180.0f;
        float step = Math.max(-maxStep, Math.min(maxStep, difference));
        return current + step;
    }

    private static float approachValue(float current, float target, float maxStep) {
        float difference = target - current;
        float step = Math.max(-maxStep, Math.min(maxStep, difference));
        return current + step;
    }

    private static void teleport(Object entity, Object location) throws Exception {
        call(ENTITY_API, entity, "teleport", new Class<?>[]{classFor(LOCATION_API)}, cloneLocation(location));
    }

    private static double sq(double value) { return value * value; }
    private static double clamp(double value, double min, double max) { return Math.max(min, Math.min(max, value)); }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    private static String fmt(double value) { return String.format(Locale.US, "%.2f", value); }
    private static String state(boolean value) { return value ? "§aВКЛ" : "§cВЫКЛ"; }
    private static Integer parseInteger(String value) { try { return Integer.parseInt(value); } catch (NumberFormatException error) { return null; } }
    private static Double parseDouble(String value) { try { return Double.parseDouble(value); } catch (NumberFormatException error) { return null; } }

    private boolean isPlayer(CommandSender sender) {
        try { return classFor(PLAYER_API).isInstance(sender); }
        catch (Throwable ignored) { return false; }
    }

    private Object requirePlayer(CommandSender sender) {
        if (!isPlayer(sender)) {
            message(sender, "&cЭта команда доступна только игроку.");
            return null;
        }
        return sender;
    }

    private boolean requireUse(CommandSender sender) {
        try {
            if (hasPermission(sender, "skyops.use") || hasPermission(sender, "skyops.admin")) return true;
        } catch (Exception ignored) { }
        message(sender, "&cУ тебя нет права skyops.use.");
        return false;
    }

    private boolean requireAdmin(CommandSender sender) {
        try {
            if (hasPermission(sender, "skyops.admin")) return true;
        } catch (Exception ignored) { }
        message(sender, "&cНастройки доступны только администраторам.");
        return false;
    }

    private static boolean hasPermission(CommandSender sender, String permission) throws Exception {
        return (Boolean) classFor("org.bukkit.command.CommandSender").getMethod("hasPermission", String.class).invoke(sender, permission);
    }

    private static void message(CommandSender sender, String text) {
        try {
            classFor("org.bukkit.command.CommandSender").getMethod("sendMessage", String.class).invoke(sender, text.replace('&', '§'));
        } catch (Throwable ignored) { }
    }

    private void notifyOwner(Drone drone, String text) {
        messageById(drone.owner, text);
    }

    private void messageById(UUID playerId, String text) {
        try {
            Object player = getPlayer(playerId);
            if (player != null) message((CommandSender) player, text);
        } catch (Throwable ignored) { }
    }

    private String describeTarget(Drone drone) {
        try {
            return String.format(Locale.US, "%.1f %.1f %.1f", coordinate(drone.targetLocation, "getX"), coordinate(drone.targetLocation, "getY"), coordinate(drone.targetLocation, "getZ"));
        } catch (Throwable ignored) { return "координаты"; }
    }

    private void updatePilotSpeed() {
        for (Session session : sessions.values()) {
            if (!session.pilot) continue;
            try {
                Object player = getPlayer(session.playerId);
                Drone drone = drones.get(session.droneId);
                double speed = drone == null ? fpvSpeed : effectiveManualSpeed(drone);
                if (player != null) call(PLAYER_API, player, "setFlySpeed", new Class<?>[]{float.class}, (float) speed);
            } catch (Throwable ignored) { }
        }
    }

    // ---------------------------------------------------------------------
    // Internal data types
    // ---------------------------------------------------------------------

    private enum DroneType { FPV, SHAHED }
    private enum ControlMode {
        FREE("free", "свободный"),
        PRECISE("precise", "точный");
        final String configName;
        final String displayName;
        ControlMode(String configName, String displayName) {
            this.configName = configName;
            this.displayName = displayName;
        }
    }

    private static final class Drone {
        final int id;
        final DroneType type;
        final UUID owner;
        final String ownerName;
        final Object world;
        final List<ModelPart> modelParts = new ArrayList<>();
        Object origin;
        Object location;
        Object previousLocation;
        Object targetLocation;
        Object lastModelLocation;
        UUID pilot;
        ControlMode controlMode = ControlMode.PRECISE;
        float lastModelYaw;
        float lastModelPitch;
        float navigationYaw;
        float navigationPitch;
        double speed;
        float lastYaw;
        float lastPitch;
        int idleTicks;
        int animationTicks;
        int soundTicks;
        int positionUpdateCounter;
        int modelUpdateCounter;
        Object soundLastLocation;
        boolean diveSounded;

        Drone(int id, DroneType type, UUID owner, Object world) throws Exception {
            this.id = id;
            this.type = type;
            this.owner = owner;
            this.world = world;
            Object player = getPlayer(owner);
            this.ownerName = player == null ? owner.toString() : playerName(player);
        }

        String label() { return type == DroneType.FPV ? "FPV" : "Shahed"; }
    }

    private static final class PartSpec {
        final String material;
        final double x, y, z;
        final boolean rotor;
        final double phase;
        // Block size, optional static rotation (axis 'Y' or 'Z', degrees) and spin speed (rad/tick).
        final double sx, sy, sz;
        final char axis;
        final double angleDeg;
        final double spinSpeed;

        PartSpec(String material, double x, double y, double z, boolean rotor, double phase) {
            this(material, x, y, z, 1.0, 1.0, 1.0, 'N', 0.0, 0.0, rotor, phase);
        }

        PartSpec(String material, double x, double y, double z, double sx, double sy, double sz,
                 char axis, double angleDeg, double spinSpeed, boolean rotor, double phase) {
            this.material = material;
            this.x = x; this.y = y; this.z = z;
            this.sx = sx; this.sy = sy; this.sz = sz;
            this.axis = axis; this.angleDeg = angleDeg; this.spinSpeed = spinSpeed;
            this.rotor = rotor; this.phase = phase;
        }

        static PartSpec box(String material, double x, double y, double z, double sx, double sy, double sz) {
            return new PartSpec(material, x, y, z, sx, sy, sz, 'N', 0.0, 0.0, false, 0.0);
        }

        static PartSpec turned(String material, double x, double y, double z, double sx, double sy, double sz,
                               char axis, double angleDeg) {
            return new PartSpec(material, x, y, z, sx, sy, sz, axis, angleDeg, 0.0, false, 0.0);
        }

        static PartSpec spinning(String material, double x, double y, double z, double sx, double sy, double sz,
                                 char axis, double phaseRad, double speed) {
            return new PartSpec(material, x, y, z, sx, sy, sz, axis, 0.0, speed, false, phaseRad);
        }
    }

    private static final class ModelPart {
        final Object entity;
        final double x, y, z;
        final boolean rotor;
        final double phase;
        final PartSpec spec;
        final boolean display;
        ModelPart(Object entity, PartSpec spec, boolean display) {
            this.entity = entity;
            this.spec = spec;
            this.display = display;
            this.x = spec.x; this.y = spec.y; this.z = spec.z;
            this.rotor = spec.rotor; this.phase = spec.phase;
        }
    }

    private static final class Session {
        UUID playerId;
        int droneId;
        boolean pilot;
        Object originalLocation;
        Object originalGameMode;
        float originalFlySpeed;
        boolean originalAllowFlight;
        boolean originalFlying;
        Integer originalViewDistance;
        boolean viewDistanceChanged;
    }
}
