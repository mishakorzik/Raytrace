// The light the server sent, kept from the chunk and light-update packets as they came and read in the game's own layout (a
// section's nibbles at (y << 8 | z << 4 | x), the low nibble first). mineflayer's own light reading does not match that layout
// for light updates, so the light checks read it here instead.
function bit(mask, index) {
  const word = mask && mask[index >> 6];
  if (!word) return false;
  const half = (index & 63) < 32 ? word[1] : word[0];
  return ((half >>> (index & 31)) & 1) === 1;
}

function track(client, minY) {
  // "x,z,layer" -> light section index -> Uint8Array(2048) or null (dark)
  const columns = new Map();

  function load(x, z, layer, mask, empty, arrays) {
    const key = x + ',' + z + ',' + layer;
    let sections = columns.get(key);
    if (!sections) {
      sections = new Map();
      columns.set(key, sections);
    }
    let next = 0;
    for (let index = 0; index < 64; index++) {
      if (bit(mask, index)) {
        const data = arrays[next++];
        sections.set(index, data ? Uint8Array.from(data) : null);
      } else if (bit(empty, index)) {
        sections.set(index, null);
      }
    }
  }

  function onPacket(packet, x, z) {
    if (!packet.skyLightMask && !packet.blockLightMask) return;
    try {
      load(x, z, 'sky', packet.skyLightMask, packet.emptySkyLightMask, packet.skyLight || []);
      load(x, z, 'block', packet.blockLightMask, packet.emptyBlockLightMask, packet.blockLight || []);
    } catch (error) {
      light.error = light.error || String(error && error.stack || error);
    }
  }

  client.on('map_chunk', (packet) => {
    // A new chunk replaces everything the client had for it.
    columns.delete(packet.x + ',' + packet.z + ',sky');
    columns.delete(packet.x + ',' + packet.z + ',block');
    onPacket(packet, packet.x, packet.z);
  });
  client.on('update_light', (packet) => onPacket(packet, packet.chunkX, packet.chunkZ));

  // The light at a block, or undefined when the client got none for its section.
  function light(layer, x, y, z) {
    const sections = columns.get((x >> 4) + ',' + (z >> 4) + ',' + layer);
    const index = ((y - (typeof minY === 'function' ? minY() : minY)) >> 4) + 1;
    if (!sections || !sections.has(index)) return undefined;
    const data = sections.get(index);
    if (data === null) return 0;
    const at = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    const byte = data[at >> 1];
    return (at & 1) ? (byte >> 4) & 15 : byte & 15;
  }
  return light;
}

module.exports = { track };
