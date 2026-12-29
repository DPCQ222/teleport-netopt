package com.teleportnetopt.forge.fakes;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.player.ForgePlayerSession;

import java.util.ArrayList;
import java.util.List;

/** Test double for ForgePlayerSession. */
public final class FakePlayerSession implements ForgePlayerSession {
    private final PlayerSessionKey sessionKey;
    private final String playerName;
    private String dimensionId;
    private int chunkX;
    private int chunkZ;
    private int viewDistance;
    private int generation = 1;
    private boolean open = true;
    private boolean alive = true;
    private boolean changingDimension = false;
    public final List<String> disconnectReasons = new ArrayList<>();

    public FakePlayerSession(PlayerSessionKey sessionKey, String playerName, String dimensionId,
                             int chunkX, int chunkZ, int viewDistance) {
        this.sessionKey = sessionKey;
        this.playerName = playerName;
        this.dimensionId = dimensionId;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.viewDistance = viewDistance;
    }

    @Override public PlayerSessionKey sessionKey() { return sessionKey; }
    @Override public String playerName() { return playerName; }
    @Override public String dimensionId() { return dimensionId; }
    @Override public int chunkX() { return chunkX; }
    @Override public int chunkZ() { return chunkZ; }
    @Override public int viewDistance() { return viewDistance; }
    @Override public int currentGeneration() { return generation; }
    @Override public boolean isConnectionOpen() { return open; }
    @Override public boolean isAlive() { return alive; }
    @Override public boolean isChangingDimension() { return changingDimension; }

    public void setChangingDimension(boolean changing) { this.changingDimension = changing; }
    public void setAlive(boolean alive) { this.alive = alive; }
    public void setViewDistance(int vd) { this.viewDistance = vd; }

    @Override
    public int incrementGeneration(String reason) {
        return ++generation;
    }

    @Override
    public void updateDimension(String newDimensionId, int newChunkX, int newChunkZ) {
        this.dimensionId = newDimensionId;
        this.chunkX = newChunkX;
        this.chunkZ = newChunkZ;
        this.changingDimension = false;
    }

    @Override
    public void updateChunkPos(int newChunkX, int newChunkZ) {
        this.chunkX = newChunkX;
        this.chunkZ = newChunkZ;
    }

    @Override
    public void markClosed() {
        this.open = false;
    }

    @Override
    public void requestDisconnect(String reason) {
        disconnectReasons.add(reason);
        this.open = false;
    }
}
