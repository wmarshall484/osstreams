// SPDX-License-Identifier: Apache-2.0
package javatest;

import com.ibm.streams.operator.AbstractOperator;
import com.ibm.streams.operator.OperatorContext;
import com.ibm.streams.operator.OutputTuple;
import com.ibm.streams.operator.StreamingInput;
import com.ibm.streams.operator.Tuple;
import com.ibm.streams.operator.model.InputPortSet;
import com.ibm.streams.operator.model.InputPorts;
import com.ibm.streams.operator.model.OutputPortSet;
import com.ibm.streams.operator.model.OutputPorts;
import com.ibm.streams.operator.model.PrimitiveOperator;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;

/**
 * For every 100th tuple, draws an image with AWT (headless), checks that its PNG (deflated and
 * inflated by java.util.zip) reads back, and submits a checksum of its pixels. Its initialization
 * writes and reads a file through NIO.
 */
@PrimitiveOperator(
    name = "Draw",
    namespace = "javatest",
    description = "Draws an image with AWT for every 100th tuple and submits a checksum of it.")
@InputPorts({@InputPortSet(cardinality = 1, description = "Tuples with an int64 id.")})
@OutputPorts({@OutputPortSet(cardinality = 1, description = "id and the checksum, in hex.")})
public class Draw extends AbstractOperator {

  @Override
  public void initialize(OperatorContext context) throws Exception {
    super.initialize(context);
    Path f = Files.createTempFile("javatest", ".txt");
    try {
      Files.write(f, "nio".getBytes(StandardCharsets.UTF_8));
      if (!"nio".equals(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)))
        throw new IllegalStateException("NIO read back something else");
    } finally {
      Files.delete(f);
    }
  }

  @Override
  public void process(StreamingInput<Tuple> port, Tuple tuple) throws Exception {
    long id = tuple.getLong("id");
    if (id % 100 != 0) return;
    int n = (int) (id / 100);
    BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = img.createGraphics();
    g.setColor(new Color((n * 40) % 256, 128, 255 - (n * 9) % 256));
    g.fillRect(0, 0, 64, 64);
    g.setColor(Color.WHITE);
    g.drawLine(0, 0, 63, n % 64);
    g.fillRect(8, 8, 8 + n, 16);
    g.dispose();

    int[] px = img.getRGB(0, 0, 64, 64, null, 0, 64);
    CRC32 crc = new CRC32();
    for (int p : px) {
      crc.update(p >>> 24);
      crc.update(p >>> 16);
      crc.update(p >>> 8);
      crc.update(p);
    }

    ByteArrayOutputStream png = new ByteArrayOutputStream();
    if (!ImageIO.write(img, "png", png)) throw new IllegalStateException("no PNG writer");
    BufferedImage back = ImageIO.read(new ByteArrayInputStream(png.toByteArray()));
    if (back == null || back.getRGB(63, 63) != img.getRGB(63, 63))
      throw new IllegalStateException("the PNG did not read back");

    OutputTuple out = getOutput(0).newTuple();
    out.setLong("id", id);
    out.setString("digest", Long.toHexString(crc.getValue()));
    getOutput(0).submit(out);
  }
}
