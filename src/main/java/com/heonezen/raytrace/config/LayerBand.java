package com.heonezen.raytrace.config;

// One band of fake terrain: every Y below belowY, down to the next band or the world floor. block is a block id ("minecraft:stone").
public record LayerBand(int belowY, String block) {}
