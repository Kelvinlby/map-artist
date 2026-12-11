import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.item.Items;
import net.minecraft.world.flag.FeatureFlags;
import java.io.*;
import java.util.*;

public class MapColorDump {
  public static void main(String[] a) throws Exception {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    PrintWriter out = new PrintWriter(new FileWriter(a[0]));
    for (Block b : BuiltInRegistries.BLOCK) {
      String id = BuiltInRegistries.BLOCK.getKey(b).toString();
      BlockState d = b.defaultBlockState();
      boolean fullCol=false, solidRender=false, survives=true;
      try { fullCol = d.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO); } catch (Throwable t) {}
      try { solidRender = d.isSolidRender(); } catch (Throwable t) {}
      try { survives = !d.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty(); } catch (Throwable t) {}
      boolean item = b.asItem() != Items.AIR;
      boolean vanillaOnly = FeatureFlags.VANILLA_SET.isSubsetOf(FeatureFlags.VANILLA_SET) && b.requiredFeatures().isSubsetOf(FeatureFlags.DEFAULT_FLAGS);
      out.println("B\t"+id+"\t"+b.getClass().getSimpleName()+"\t"+(b instanceof FallingBlock)+"\t"+fullCol+"\t"+solidRender+"\t"+survives+"\t"+item+"\t"+vanillaOnly+"\t"+d.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).id);
      for (BlockState s : b.getStateDefinition().getPossibleStates()) {
        StringBuilder sb = new StringBuilder();
        for (Property<?> p : s.getProperties()) { if (sb.length()>0) sb.append(','); sb.append(p.getName()).append('=').append(s.getValue(p).toString().toLowerCase()); }
        out.println("S\t"+id+"\t"+sb+"\t"+s.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).id);
      }
    }
    out.close();
    System.out.println("done "+BuiltInRegistries.BLOCK.size());
  }
}
