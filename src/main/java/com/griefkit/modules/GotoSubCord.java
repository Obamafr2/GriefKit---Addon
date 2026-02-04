package com.griefkit.modules;



import com.griefkit.GriefKit;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.util.math.Vec3d;



public class GotoSubCord extends Module
{
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    public final Setting<Double> x = sgGeneral.add(new DoubleSetting.Builder()
        .name("x")
        .description("Sub Cord X")
        .defaultValue(0)
        .range(0, 1)
        .build()
    );

    public final Setting<Double> z = sgGeneral.add(new DoubleSetting.Builder()
        .name("z")
        .description("Sub Cord Z")
        .defaultValue(0)
        .range(0, 1)
        .build()
    );

    public double targetX = 0;

    public double targetZ = 0;

    public GotoSubCord()
    {
        super(GriefKit.CATEGORY, "GotoSubCord", "Goes in a straight line towards the subcord you give and stops once there.");
    }

    @Override
    public void onActivate()
    {
        targetX = Math.floor(mc.player.getX()) + x.get();
        targetZ = Math.floor(mc.player.getZ()) + z.get();
        info(String.valueOf(targetX));
        info(String.valueOf(targetZ));
    }

    @Override
    public void onDeactivate()
    {
        mc.options.forwardKey.setPressed(false);
        Input.setKeyState(mc.options.forwardKey, false);
        mc.player.setVelocity(0, 0, 0);
        targetX = 0;
        targetZ = 0;
    }




    @EventHandler
    private void onTick(TickEvent.Pre event)
    {
        Vec3d playerpos = new Vec3d(mc.player.getX(), 0, mc.player.getZ());
        Vec3d target = new Vec3d(targetX, 0, targetZ);
        Vec3d toTarget = playerpos.relativize(target);
        if (toTarget.length() > 0.01) {
            mc.player.setVelocity(toTarget.normalize().multiply(0.00001));
            mc.player.setYaw((float) Rotations.getYaw(target));
            mc.options.forwardKey.setPressed(true);
            Input.setKeyState(mc.options.forwardKey, true);
        } else {
            this.toggle();
            mc.options.forwardKey.setPressed(false);
            Input.setKeyState(mc.options.forwardKey, false);
            mc.player.setVelocity(0,0,0);
        }
    }

}
