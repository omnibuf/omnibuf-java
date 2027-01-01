package com.omnibuf.bench;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.google.flatbuffers.FlatBufferBuilder;
import com.google.flatbuffers.Table;
import com.omnibuf.OmniBufMapper;
import com.omnibuf.OmniBufProtobuf;
import com.omnibuf.conformance.ConformanceModels.AnnotatedLocation;
import com.omnibuf.conformance.ConformanceModels.AnnotatedNeighbor;
import com.omnibuf.conformance.ConformanceModels.AnnotatedPeerUpdate;
import com.omnibuf.pb.bench.Location;
import com.omnibuf.pb.bench.Neighbor;
import com.omnibuf.pb.bench.OmniBufLocation;
import com.omnibuf.pb.bench.OmniBufNeighbor;
import com.omnibuf.pb.bench.OmniBufPeerUpdate;
import com.omnibuf.pb.bench.OpaqueLocation;
import com.omnibuf.pb.bench.OpaquePeerUpdate;
import com.omnibuf.pb.bench.PeerUpdate;
import com.omnibuf.pb.bench.PeerUpdateOmniBuf;
import com.omnibuf.wire.IntArrayList;
import com.omnibuf.wire.PrefixVarint;
import com.omnibuf.wire.Utf8Validator;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import org.apache.avro.Schema;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.Encoder;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.io.ResolvingDecoder;
import org.apache.avro.specific.SpecificData;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.apache.avro.specific.SpecificRecordBase;
import org.capnproto.ArrayOutputStream;
import org.capnproto.MessageBuilder;
import org.capnproto.MessageReader;
import org.capnproto.PrimitiveList;
import org.capnproto.SegmentBuilder;
import org.capnproto.SegmentReader;
import org.capnproto.Serialize;
import org.capnproto.StructBuilder;
import org.capnproto.StructFactory;
import org.capnproto.StructList;
import org.capnproto.StructReader;
import org.capnproto.StructSize;
import org.capnproto.Text;
import org.capnproto.TextList;
import org.msgpack.jackson.dataformat.MessagePackFactory;

/**
 * Reproducible Java 21 benchmark runner on the canonical 11-field {@code PeerUpdate} workload
 * and large/embedded-growth stress workloads.
 *
 * <p>Performs upfront wire-byte and full 11-field checksum parity assertions across all codecs,
 * executes JVM C2 JIT warmup before timed measurement, escapes serialized {@code byte[]} outputs
 * into {@link #BYTE_SINK} and {@link #SINK} so C2 cannot scalar-replace allocations, prints
 * console tables, and writes structured results to {@code testdata/benchmarks.json} (unless invoked
 * with {@code --smoke}).
 */
public final class BenchmarkMain {

    private static final long FULL_WARMUP_NANOS = 400_000_000L;
    private static final long FULL_MEASURE_NANOS = 600_000_000L;
    private static final long SMOKE_WARMUP_NANOS = 2_500_000L;
    private static final long SMOKE_MEASURE_NANOS = 4_000_000L;

    private static final long INITIAL_SEQ = 9_876_543_210L;
    private static final int LARGE_DC_BYTES = 20_480;
    private static final int LARGE_ROUTER_BYTES = 18_432;

    /** Public volatile scalar sink preventing C2 dead-code elimination across benchmark loops. */
    public static volatile long SINK = 0L;

    /** Public volatile array sink preventing C2 escape-analysis scalar replacement of byte[]. */
    public static volatile byte[] BYTE_SINK;

    private BenchmarkMain() {}

    private static long consumeBytes(byte[] out) {
        BYTE_SINK = out;
        int len = out.length;
        long v = len == 0 ? 0L : ((out[0] & 0xFFL) ^ ((out[len - 1] & 0xFFL) << 8) ^ len);
        SINK ^= v;
        return v;
    }

    // ========================================================================
    // Jackson POJOs for JSON and MessagePack comparison
    // ========================================================================

    public static final class JacksonLocation {
        @JsonProperty("region")
        public String region;

        @JsonProperty("datacenter")
        public String datacenter;

        @JsonProperty("city")
        public String city;

        @JsonProperty("rack")
        public long rack;

        @JsonProperty("latitude")
        public float latitude;

        @JsonProperty("longitude")
        public float longitude;

        public JacksonLocation() {}

        public JacksonLocation(
                String region,
                String datacenter,
                String city,
                long rack,
                float latitude,
                float longitude) {
            this.region = region;
            this.datacenter = datacenter;
            this.city = city;
            this.rack = rack;
            this.latitude = latitude;
            this.longitude = longitude;
        }
    }

    public static final class JacksonNeighbor {
        @JsonProperty("peer_asn")
        public long peerAsn;

        @JsonProperty("router")
        public String router;

        @JsonProperty("latency_us")
        public long latencyUs;

        @JsonProperty("established")
        public boolean established;

        public JacksonNeighbor() {}

        public JacksonNeighbor(long peerAsn, String router, long latencyUs, boolean established) {
            this.peerAsn = peerAsn;
            this.router = router;
            this.latencyUs = latencyUs;
            this.established = established;
        }
    }

    public static final class JacksonPeerUpdate {
        @JsonProperty("asn")
        public long asn;

        @JsonProperty("router_id")
        public String routerId;

        @JsonProperty("active")
        public boolean active;

        @JsonProperty("uptime_sec")
        public long uptimeSec;

        @JsonProperty("rssi_dbm")
        public int rssiDbm;

        @JsonProperty("cpu_load")
        public double cpuLoad;

        @JsonProperty("tags")
        public List<String> tags;

        @JsonProperty("prefixes")
        public List<Long> prefixes;

        @JsonProperty("location")
        public JacksonLocation location;

        @JsonProperty("neighbors")
        public List<JacksonNeighbor> neighbors;

        @JsonProperty("sequence")
        public long sequence;

        public JacksonPeerUpdate() {}
    }

    // ========================================================================
    // FlatBuffers (com.google.flatbuffers:flatbuffers-java) Model & Codec
    // ========================================================================

    public static final class FlatLocation {
        public String region = "";
        public String datacenter = "";
        public String city = "";
        public int rack;
        public float latitude;
        public float longitude;

        public FlatLocation() {}

        public FlatLocation(
                String region,
                String datacenter,
                String city,
                int rack,
                float latitude,
                float longitude) {
            this.region = region;
            this.datacenter = datacenter;
            this.city = city;
            this.rack = rack;
            this.latitude = latitude;
            this.longitude = longitude;
        }
    }

    public static final class FlatNeighbor {
        public int peerAsn;
        public String router = "";
        public int latencyUs;
        public boolean established;

        public FlatNeighbor() {}

        public FlatNeighbor(int peerAsn, String router, int latencyUs, boolean established) {
            this.peerAsn = peerAsn;
            this.router = router;
            this.latencyUs = latencyUs;
            this.established = established;
        }
    }

    public static final class FlatPeerUpdate {
        public int asn;
        public String routerId = "";
        public boolean active;
        public long uptimeSec;
        public int rssiDbm;
        public double cpuLoad;
        public List<String> tags = List.of();
        public List<Integer> prefixes = List.of();
        public FlatLocation location;
        public List<FlatNeighbor> neighbors = List.of();
        public long sequence;
    }

    private static final class FbTableReader extends Table {
        void init(int pos, ByteBuffer bb) {
            __reset(pos, bb);
        }

        int fieldOffset(int vtableOffset) {
            return __offset(vtableOffset);
        }

        int indirect(int offset) {
            return __indirect(offset);
        }

        int vectorLen(int offset) {
            return __vector_len(offset);
        }

        int vectorStart(int offset) {
            return __vector(offset);
        }

        int pos() {
            return bb_pos;
        }
    }

    private static String readFlatStringStrict(byte[] raw, int fieldPos) {
        int strPos = fieldPos + PrefixVarint.getIntLE(raw, fieldPos);
        int byteLen = PrefixVarint.getIntLE(raw, strPos);
        return Utf8Validator.decodeStrict(raw, strPos + 4, byteLen);
    }

    private static byte[] encodeFlatBuffers(FlatBufferBuilder b, FlatPeerUpdate p) {
        b.clear();

        FlatLocation loc = p.location != null ? p.location : new FlatLocation();
        int regOff = b.createString(loc.region);
        int dcOff = b.createString(loc.datacenter);
        int cityOff = b.createString(loc.city);

        b.startTable(6);
        b.addOffset(0, regOff, 0);
        b.addOffset(1, dcOff, 0);
        b.addOffset(2, cityOff, 0);
        b.addInt(3, loc.rack, 0);
        b.addFloat(4, loc.latitude, 0.0d);
        b.addFloat(5, loc.longitude, 0.0d);
        int locOff = b.endTable();

        int nCount = p.neighbors.size();
        int[] neighOffs = new int[nCount];
        for (int i = nCount - 1; i >= 0; i--) {
            FlatNeighbor nb = p.neighbors.get(i);
            int rtrOff = b.createString(nb.router);
            b.startTable(4);
            b.addInt(0, nb.peerAsn, 0);
            b.addOffset(1, rtrOff, 0);
            b.addInt(2, nb.latencyUs, 0);
            b.addBoolean(3, nb.established, false);
            neighOffs[i] = b.endTable();
        }
        b.startVector(4, nCount, 4);
        for (int i = nCount - 1; i >= 0; i--) {
            b.addOffset(neighOffs[i]);
        }
        int neighborsVecOff = b.endVector();

        int tCount = p.tags.size();
        int[] tagOffs = new int[tCount];
        for (int i = tCount - 1; i >= 0; i--) {
            tagOffs[i] = b.createString(p.tags.get(i));
        }
        b.startVector(4, tCount, 4);
        for (int i = tCount - 1; i >= 0; i--) {
            b.addOffset(tagOffs[i]);
        }
        int tagsVecOff = b.endVector();

        int pCount = p.prefixes.size();
        b.startVector(4, pCount, 4);
        for (int i = pCount - 1; i >= 0; i--) {
            b.addInt(p.prefixes.get(i));
        }
        int prefixesVecOff = b.endVector();

        int routerIdOff = b.createString(p.routerId);

        b.startTable(11);
        b.addInt(0, p.asn, 0);
        b.addOffset(1, routerIdOff, 0);
        b.addBoolean(2, p.active, false);
        b.addLong(3, p.uptimeSec, 0L);
        b.addInt(4, p.rssiDbm, 0);
        b.addDouble(5, p.cpuLoad, 0.0d);
        b.addOffset(6, tagsVecOff, 0);
        b.addOffset(7, prefixesVecOff, 0);
        b.addOffset(8, locOff, 0);
        b.addOffset(9, neighborsVecOff, 0);
        b.addLong(10, p.sequence, 0L);
        int root = b.endTable();

        b.finish(root);
        return b.sizedByteArray();
    }

    private static FlatPeerUpdate decodeFlatBuffers(byte[] raw) {
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int rootPos = bb.getInt(0);
        FbTableReader tab = new FbTableReader();
        tab.init(rootPos, bb);

        FlatPeerUpdate out = new FlatPeerUpdate();
        int o;
        if ((o = tab.fieldOffset(4)) != 0) {
            out.asn = bb.getInt(o + tab.pos());
        }
        if ((o = tab.fieldOffset(6)) != 0) {
            out.routerId = readFlatStringStrict(raw, o + tab.pos());
        }
        if ((o = tab.fieldOffset(8)) != 0) {
            out.active = bb.get(o + tab.pos()) != 0;
        }
        if ((o = tab.fieldOffset(10)) != 0) {
            out.uptimeSec = bb.getLong(o + tab.pos());
        }
        if ((o = tab.fieldOffset(12)) != 0) {
            out.rssiDbm = bb.getInt(o + tab.pos());
        }
        if ((o = tab.fieldOffset(14)) != 0) {
            out.cpuLoad = bb.getDouble(o + tab.pos());
        }
        if ((o = tab.fieldOffset(16)) != 0) {
            int vecLen = tab.vectorLen(o);
            int vecStart = tab.vectorStart(o);
            List<String> tags = new ArrayList<>(vecLen);
            for (int i = 0; i < vecLen; i++) {
                tags.add(readFlatStringStrict(raw, vecStart + i * 4));
            }
            out.tags = tags;
        }
        if ((o = tab.fieldOffset(18)) != 0) {
            int vecLen = tab.vectorLen(o);
            int vecStart = tab.vectorStart(o);
            List<Integer> prefs = new ArrayList<>(vecLen);
            for (int i = 0; i < vecLen; i++) {
                prefs.add(bb.getInt(vecStart + i * 4));
            }
            out.prefixes = prefs;
        }
        if ((o = tab.fieldOffset(20)) != 0) {
            int locPos = tab.indirect(o + tab.pos());
            FbTableReader locTab = new FbTableReader();
            locTab.init(locPos, bb);
            FlatLocation loc = new FlatLocation();
            int lo;
            if ((lo = locTab.fieldOffset(4)) != 0) {
                loc.region = readFlatStringStrict(raw, lo + locTab.pos());
            }
            if ((lo = locTab.fieldOffset(6)) != 0) {
                loc.datacenter = readFlatStringStrict(raw, lo + locTab.pos());
            }
            if ((lo = locTab.fieldOffset(8)) != 0) {
                loc.city = readFlatStringStrict(raw, lo + locTab.pos());
            }
            if ((lo = locTab.fieldOffset(10)) != 0) {
                loc.rack = bb.getInt(lo + locTab.pos());
            }
            if ((lo = locTab.fieldOffset(12)) != 0) {
                loc.latitude = bb.getFloat(lo + locTab.pos());
            }
            if ((lo = locTab.fieldOffset(14)) != 0) {
                loc.longitude = bb.getFloat(lo + locTab.pos());
            }
            out.location = loc;
        }
        if ((o = tab.fieldOffset(22)) != 0) {
            int vecLen = tab.vectorLen(o);
            int vecStart = tab.vectorStart(o);
            List<FlatNeighbor> neighs = new ArrayList<>(vecLen);
            FbTableReader nTab = new FbTableReader();
            for (int i = 0; i < vecLen; i++) {
                int elemOff = vecStart + i * 4;
                int nPos = tab.indirect(elemOff);
                nTab.init(nPos, bb);
                FlatNeighbor nb = new FlatNeighbor();
                int no;
                if ((no = nTab.fieldOffset(4)) != 0) {
                    nb.peerAsn = bb.getInt(no + nTab.pos());
                }
                if ((no = nTab.fieldOffset(6)) != 0) {
                    nb.router = readFlatStringStrict(raw, no + nTab.pos());
                }
                if ((no = nTab.fieldOffset(8)) != 0) {
                    nb.latencyUs = bb.getInt(no + nTab.pos());
                }
                if ((no = nTab.fieldOffset(10)) != 0) {
                    nb.established = bb.get(no + nTab.pos()) != 0;
                }
                neighs.add(nb);
            }
            out.neighbors = neighs;
        }
        if ((o = tab.fieldOffset(24)) != 0) {
            out.sequence = bb.getLong(o + tab.pos());
        }
        return out;
    }

    private static String lookupFlatBuffersCity(byte[] raw) {
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int rootPos = bb.getInt(0);
        FbTableReader tab = new FbTableReader();
        tab.init(rootPos, bb);
        int o = tab.fieldOffset(20);
        if (o == 0) {
            return "";
        }
        int locPos = tab.indirect(o + tab.pos());
        FbTableReader locTab = new FbTableReader();
        locTab.init(locPos, bb);
        int co = locTab.fieldOffset(8);
        if (co == 0) {
            return "";
        }
        return readFlatStringStrict(raw, co + locTab.pos());
    }

    // ========================================================================
    // Apache Avro (org.apache.avro:avro) SpecificRecordBase Model & Codec
    // ========================================================================

    private static final Schema AVRO_PEER_SCHEMA = new Schema.Parser().parse("""
        {
          "type": "record",
          "name": "PeerUpdate",
          "namespace": "omnibuf.bench.v1",
          "fields": [
            {"name": "asn", "type": "int"},
            {"name": "router_id", "type": "string"},
            {"name": "active", "type": "boolean"},
            {"name": "uptime_sec", "type": "long"},
            {"name": "rssi_dbm", "type": "int"},
            {"name": "cpu_load", "type": "double"},
            {"name": "tags", "type": {"type": "array", "items": "string"}},
            {"name": "prefixes", "type": {"type": "array", "items": "int"}},
            {"name": "location", "type": {
              "type": "record",
              "name": "Location",
              "fields": [
                {"name": "region", "type": "string"},
                {"name": "datacenter", "type": "string"},
                {"name": "city", "type": "string"},
                {"name": "rack", "type": "int"},
                {"name": "latitude", "type": "float"},
                {"name": "longitude", "type": "float"}
              ]
            }},
            {"name": "neighbors", "type": {"type": "array", "items": {
              "type": "record",
              "name": "Neighbor",
              "fields": [
                {"name": "peer_asn", "type": "int"},
                {"name": "router", "type": "string"},
                {"name": "latency_us", "type": "int"},
                {"name": "established", "type": "boolean"}
              ]
            }}},
            {"name": "sequence", "type": "long"}
          ]
        }
        """);

    private static final Schema AVRO_LOCATION_SCHEMA = AVRO_PEER_SCHEMA.getField("location").schema();
    private static final Schema AVRO_NEIGHBOR_SCHEMA =
        AVRO_PEER_SCHEMA.getField("neighbors").schema().getElementType();

    public static final class AvroLocation extends SpecificRecordBase {
        public String region = "";
        public String datacenter = "";
        public String city = "";
        public int rack;
        public float latitude;
        public float longitude;

        public AvroLocation() {}

        public AvroLocation(
                String region,
                String datacenter,
                String city,
                int rack,
                float latitude,
                float longitude) {
            this.region = region;
            this.datacenter = datacenter;
            this.city = city;
            this.rack = rack;
            this.latitude = latitude;
            this.longitude = longitude;
        }

        @Override
        public Schema getSchema() {
            return AVRO_LOCATION_SCHEMA;
        }

        @Override
        public Object get(int field) {
            return switch (field) {
                case 0 -> region;
                case 1 -> datacenter;
                case 2 -> city;
                case 3 -> rack;
                case 4 -> latitude;
                case 5 -> longitude;
                default -> throw new IndexOutOfBoundsException(field);
            };
        }

        @Override
        public void put(int field, Object value) {
            switch (field) {
                case 0 -> region = value.toString();
                case 1 -> datacenter = value.toString();
                case 2 -> city = value.toString();
                case 3 -> rack = (Integer) value;
                case 4 -> latitude = (Float) value;
                case 5 -> longitude = (Float) value;
                default -> throw new IndexOutOfBoundsException(field);
            }
        }

        @Override
        protected boolean hasCustomCoders() {
            return true;
        }

        @Override
        public void customEncode(Encoder out) throws IOException {
            out.writeString(region);
            out.writeString(datacenter);
            out.writeString(city);
            out.writeInt(rack);
            out.writeFloat(latitude);
            out.writeFloat(longitude);
        }

        @Override
        public void customDecode(ResolvingDecoder in) throws IOException {
            Schema.Field[] fieldOrder = in.readFieldOrderIfDiff();
            if (fieldOrder == null) {
                region = in.readString();
                datacenter = in.readString();
                city = in.readString();
                rack = in.readInt();
                latitude = in.readFloat();
                longitude = in.readFloat();
            } else {
                for (Schema.Field f : fieldOrder) {
                    switch (f.pos()) {
                        case 0 -> region = in.readString();
                        case 1 -> datacenter = in.readString();
                        case 2 -> city = in.readString();
                        case 3 -> rack = in.readInt();
                        case 4 -> latitude = in.readFloat();
                        case 5 -> longitude = in.readFloat();
                        default -> throw new IOException("Corrupt ResolvingDecoder");
                    }
                }
            }
        }
    }

    public static final class AvroNeighbor extends SpecificRecordBase {
        public int peerAsn;
        public String router = "";
        public int latencyUs;
        public boolean established;

        public AvroNeighbor() {}

        public AvroNeighbor(int peerAsn, String router, int latencyUs, boolean established) {
            this.peerAsn = peerAsn;
            this.router = router;
            this.latencyUs = latencyUs;
            this.established = established;
        }

        @Override
        public Schema getSchema() {
            return AVRO_NEIGHBOR_SCHEMA;
        }

        @Override
        public Object get(int field) {
            return switch (field) {
                case 0 -> peerAsn;
                case 1 -> router;
                case 2 -> latencyUs;
                case 3 -> established;
                default -> throw new IndexOutOfBoundsException(field);
            };
        }

        @Override
        public void put(int field, Object value) {
            switch (field) {
                case 0 -> peerAsn = (Integer) value;
                case 1 -> router = value.toString();
                case 2 -> latencyUs = (Integer) value;
                case 3 -> established = (Boolean) value;
                default -> throw new IndexOutOfBoundsException(field);
            }
        }

        @Override
        protected boolean hasCustomCoders() {
            return true;
        }

        @Override
        public void customEncode(Encoder out) throws IOException {
            out.writeInt(peerAsn);
            out.writeString(router);
            out.writeInt(latencyUs);
            out.writeBoolean(established);
        }

        @Override
        public void customDecode(ResolvingDecoder in) throws IOException {
            Schema.Field[] fieldOrder = in.readFieldOrderIfDiff();
            if (fieldOrder == null) {
                peerAsn = in.readInt();
                router = in.readString();
                latencyUs = in.readInt();
                established = in.readBoolean();
            } else {
                for (Schema.Field f : fieldOrder) {
                    switch (f.pos()) {
                        case 0 -> peerAsn = in.readInt();
                        case 1 -> router = in.readString();
                        case 2 -> latencyUs = in.readInt();
                        case 3 -> established = in.readBoolean();
                        default -> throw new IOException("Corrupt ResolvingDecoder");
                    }
                }
            }
        }
    }

    public static final class AvroPeerUpdate extends SpecificRecordBase {
        public int asn;
        public String routerId = "";
        public boolean active;
        public long uptimeSec;
        public int rssiDbm;
        public double cpuLoad;
        public List<String> tags;
        public List<Integer> prefixes;
        public AvroLocation location;
        public List<AvroNeighbor> neighbors;
        public long sequence;

        public AvroPeerUpdate() {}

        @Override
        public Schema getSchema() {
            return AVRO_PEER_SCHEMA;
        }

        @Override
        public Object get(int field) {
            return switch (field) {
                case 0 -> asn;
                case 1 -> routerId;
                case 2 -> active;
                case 3 -> uptimeSec;
                case 4 -> rssiDbm;
                case 5 -> cpuLoad;
                case 6 -> tags;
                case 7 -> prefixes;
                case 8 -> location;
                case 9 -> neighbors;
                case 10 -> sequence;
                default -> throw new IndexOutOfBoundsException(field);
            };
        }

        @Override
        @SuppressWarnings("unchecked")
        public void put(int field, Object value) {
            switch (field) {
                case 0 -> asn = (Integer) value;
                case 1 -> routerId = value.toString();
                case 2 -> active = (Boolean) value;
                case 3 -> uptimeSec = (Long) value;
                case 4 -> rssiDbm = (Integer) value;
                case 5 -> cpuLoad = (Double) value;
                case 6 -> tags = (List<String>) value;
                case 7 -> prefixes = (List<Integer>) value;
                case 8 -> location = (AvroLocation) value;
                case 9 -> neighbors = (List<AvroNeighbor>) value;
                case 10 -> sequence = (Long) value;
                default -> throw new IndexOutOfBoundsException(field);
            }
        }

        @Override
        protected boolean hasCustomCoders() {
            return true;
        }

        @Override
        public void customEncode(Encoder out) throws IOException {
            out.writeInt(asn);
            out.writeString(routerId);
            out.writeBoolean(active);
            out.writeLong(uptimeSec);
            out.writeInt(rssiDbm);
            out.writeDouble(cpuLoad);

            int tSize = tags.size();
            out.writeArrayStart();
            out.setItemCount(tSize);
            for (int i = 0; i < tSize; i++) {
                out.startItem();
                out.writeString(tags.get(i));
            }
            out.writeArrayEnd();

            int pSize = prefixes.size();
            out.writeArrayStart();
            out.setItemCount(pSize);
            for (int i = 0; i < pSize; i++) {
                out.startItem();
                out.writeInt(prefixes.get(i));
            }
            out.writeArrayEnd();

            AvroLocation loc = location != null ? location : new AvroLocation();
            loc.customEncode(out);

            int nSize = neighbors.size();
            out.writeArrayStart();
            out.setItemCount(nSize);
            for (int i = 0; i < nSize; i++) {
                out.startItem();
                neighbors.get(i).customEncode(out);
            }
            out.writeArrayEnd();

            out.writeLong(sequence);
        }

        @Override
        public void customDecode(ResolvingDecoder in) throws IOException {
            Schema.Field[] fieldOrder = in.readFieldOrderIfDiff();
            if (fieldOrder == null) {
                asn = in.readInt();
                routerId = in.readString();
                active = in.readBoolean();
                uptimeSec = in.readLong();
                rssiDbm = in.readInt();
                cpuLoad = in.readDouble();

                long size0 = in.readArrayStart();
                List<String> tagsList = new ArrayList<>((int) size0);
                for (; size0 > 0; size0 = in.arrayNext()) {
                    for (long i = 0; i < size0; i++) {
                        tagsList.add(in.readString());
                    }
                }
                tags = tagsList;

                long size1 = in.readArrayStart();
                List<Integer> prefList = new ArrayList<>((int) size1);
                for (; size1 > 0; size1 = in.arrayNext()) {
                    for (long i = 0; i < size1; i++) {
                        prefList.add(in.readInt());
                    }
                }
                prefixes = prefList;

                AvroLocation loc = new AvroLocation();
                loc.customDecode(in);
                location = loc;

                long size2 = in.readArrayStart();
                List<AvroNeighbor> neighList = new ArrayList<>((int) size2);
                for (; size2 > 0; size2 = in.arrayNext()) {
                    for (long i = 0; i < size2; i++) {
                        AvroNeighbor nb = new AvroNeighbor();
                        nb.customDecode(in);
                        neighList.add(nb);
                    }
                }
                neighbors = neighList;

                sequence = in.readLong();
            } else {
                throw new IOException("Unexpected schema evolution in benchmark");
            }
        }
    }

    private static final class AvroCodec {
        private final SpecificDatumWriter<AvroPeerUpdate> writer;
        private final SpecificDatumReader<AvroPeerUpdate> reader;
        private final ByteArrayOutputStream outBuf;
        private BinaryEncoder encoder;
        private BinaryDecoder decoder;
        private BinaryDecoder lookupDecoder;

        AvroCodec(int initialCapacity) {
            SpecificData specificData = new SpecificData();
            specificData.setCustomCoders(true);
            specificData.setFastReaderEnabled(false);
            this.writer = new SpecificDatumWriter<>(AVRO_PEER_SCHEMA, specificData);
            this.reader = new SpecificDatumReader<>(AVRO_PEER_SCHEMA, AVRO_PEER_SCHEMA, specificData);
            this.outBuf = new ByteArrayOutputStream(initialCapacity);
        }

        byte[] encode(AvroPeerUpdate msg) {
            try {
                outBuf.reset();
                encoder = EncoderFactory.get().blockingBinaryEncoder(outBuf, encoder);
                writer.write(msg, encoder);
                encoder.flush();
                return outBuf.toByteArray();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        AvroPeerUpdate decode(byte[] raw) {
            try {
                decoder = DecoderFactory.get().binaryDecoder(raw, decoder);
                return reader.read(new AvroPeerUpdate(), decoder);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        String lookupCity(byte[] raw) {
            try {
                lookupDecoder = DecoderFactory.get().binaryDecoder(raw, lookupDecoder);
                lookupDecoder.readInt(); // asn
                lookupDecoder.skipString(); // router_id
                lookupDecoder.readBoolean(); // active
                lookupDecoder.readLong(); // uptime_sec
                lookupDecoder.readInt(); // rssi_dbm
                lookupDecoder.readDouble(); // cpu_load
                for (long i = lookupDecoder.skipArray(); i != 0; i = lookupDecoder.skipArray()) {
                    for (long j = 0; j < i; j++) {
                        lookupDecoder.skipString();
                    }
                }
                for (long i = lookupDecoder.skipArray(); i != 0; i = lookupDecoder.skipArray()) {
                    for (long j = 0; j < i; j++) {
                        lookupDecoder.readInt();
                    }
                }
                lookupDecoder.skipString(); // location.region
                lookupDecoder.skipString(); // location.datacenter
                return lookupDecoder.readString(); // location.city
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    // ========================================================================
    // Cap'n Proto (org.capnproto:runtime) Struct Definitions & Codec
    // ========================================================================

    private static final class CapnpLocation {
        static final StructSize STRUCT_SIZE = new StructSize((short) 2, (short) 3);

        static final StructFactory<Builder, Reader> FACTORY = new StructFactory<>() {
            @Override
            public Builder constructBuilder(
                    SegmentBuilder segment, int data, int pointers, int dataSize, short pointerCount) {
                return new Builder(segment, data, pointers, dataSize, pointerCount);
            }

            @Override
            public Reader constructReader(
                    SegmentReader segment,
                    int data,
                    int pointers,
                    int dataSize,
                    short pointerCount,
                    int nestingLimit) {
                return new Reader(segment, data, pointers, dataSize, pointerCount, nestingLimit);
            }

            @Override
            public StructSize structSize() {
                return STRUCT_SIZE;
            }

            @Override
            public Reader asReader(Builder builder) {
                return builder.asReader();
            }
        };

        static final class Builder extends StructBuilder {
            Builder(SegmentBuilder segment, int data, int pointers, int dataSize, short pointerCount) {
                super(segment, data, pointers, dataSize, pointerCount);
            }

            Reader asReader() {
                return new Reader(segment, data, pointers, dataSize, pointerCount, Integer.MAX_VALUE);
            }

            void setRack(int value) {
                _setIntField(0, value);
            }

            void setLatitude(float value) {
                _setFloatField(1, value);
            }

            void setLongitude(float value) {
                _setFloatField(2, value);
            }

            void setRegion(String value) {
                _setPointerField(Text.factory, 0, new Text.Reader(value));
            }

            void setDatacenter(String value) {
                _setPointerField(Text.factory, 1, new Text.Reader(value));
            }

            void setCity(String value) {
                _setPointerField(Text.factory, 2, new Text.Reader(value));
            }
        }

        static final class Reader extends StructReader {
            Reader(
                    SegmentReader segment,
                    int data,
                    int pointers,
                    int dataSize,
                    short pointerCount,
                    int nestingLimit) {
                super(segment, data, pointers, dataSize, pointerCount, nestingLimit);
            }

            int getRack() {
                return _getIntField(0);
            }

            float getLatitude() {
                return _getFloatField(1);
            }

            float getLongitude() {
                return _getFloatField(2);
            }

            Text.Reader getRegion() {
                return _getPointerField(Text.factory, 0);
            }

            Text.Reader getDatacenter() {
                return _getPointerField(Text.factory, 1);
            }

            Text.Reader getCity() {
                return _getPointerField(Text.factory, 2);
            }
        }
    }

    private static final class CapnpNeighbor {
        static final StructSize STRUCT_SIZE = new StructSize((short) 2, (short) 1);

        static final StructFactory<Builder, Reader> FACTORY = new StructFactory<>() {
            @Override
            public Builder constructBuilder(
                    SegmentBuilder segment, int data, int pointers, int dataSize, short pointerCount) {
                return new Builder(segment, data, pointers, dataSize, pointerCount);
            }

            @Override
            public Reader constructReader(
                    SegmentReader segment,
                    int data,
                    int pointers,
                    int dataSize,
                    short pointerCount,
                    int nestingLimit) {
                return new Reader(segment, data, pointers, dataSize, pointerCount, nestingLimit);
            }

            @Override
            public StructSize structSize() {
                return STRUCT_SIZE;
            }

            @Override
            public Reader asReader(Builder builder) {
                return builder.asReader();
            }
        };

        static final StructList.Factory<Builder, Reader> LIST_FACTORY = StructList.newFactory(FACTORY);

        static final class Builder extends StructBuilder {
            Builder(SegmentBuilder segment, int data, int pointers, int dataSize, short pointerCount) {
                super(segment, data, pointers, dataSize, pointerCount);
            }

            Reader asReader() {
                return new Reader(segment, data, pointers, dataSize, pointerCount, Integer.MAX_VALUE);
            }

            void setPeerAsn(int value) {
                _setIntField(0, value);
            }

            void setLatencyUs(int value) {
                _setIntField(1, value);
            }

            void setEstablished(boolean value) {
                _setBooleanField(64, value);
            }

            void setRouter(String value) {
                _setPointerField(Text.factory, 0, new Text.Reader(value));
            }
        }

        static final class Reader extends StructReader {
            Reader(
                    SegmentReader segment,
                    int data,
                    int pointers,
                    int dataSize,
                    short pointerCount,
                    int nestingLimit) {
                super(segment, data, pointers, dataSize, pointerCount, nestingLimit);
            }

            int getPeerAsn() {
                return _getIntField(0);
            }

            int getLatencyUs() {
                return _getIntField(1);
            }

            boolean getEstablished() {
                return _getBooleanField(64);
            }

            Text.Reader getRouter() {
                return _getPointerField(Text.factory, 0);
            }
        }
    }

    private static final class CapnpPeerUpdate {
        static final StructSize STRUCT_SIZE = new StructSize((short) 5, (short) 5);

        static final StructFactory<Builder, Reader> FACTORY = new StructFactory<>() {
            @Override
            public Builder constructBuilder(
                    SegmentBuilder segment, int data, int pointers, int dataSize, short pointerCount) {
                return new Builder(segment, data, pointers, dataSize, pointerCount);
            }

            @Override
            public Reader constructReader(
                    SegmentReader segment,
                    int data,
                    int pointers,
                    int dataSize,
                    short pointerCount,
                    int nestingLimit) {
                return new Reader(segment, data, pointers, dataSize, pointerCount, nestingLimit);
            }

            @Override
            public StructSize structSize() {
                return STRUCT_SIZE;
            }

            @Override
            public Reader asReader(Builder builder) {
                return builder.asReader();
            }
        };

        static final class Builder extends StructBuilder {
            Builder(SegmentBuilder segment, int data, int pointers, int dataSize, short pointerCount) {
                super(segment, data, pointers, dataSize, pointerCount);
            }

            Reader asReader() {
                return new Reader(segment, data, pointers, dataSize, pointerCount, Integer.MAX_VALUE);
            }

            void setAsn(int value) {
                _setIntField(0, value);
            }

            void setActive(boolean value) {
                _setBooleanField(32, value);
            }

            void setUptimeSec(long value) {
                _setLongField(1, value);
            }

            void setRssiDbm(int value) {
                _setIntField(4, value);
            }

            void setCpuLoad(double value) {
                _setDoubleField(3, value);
            }

            void setSequence(long value) {
                _setLongField(4, value);
            }

            void setRouterId(String value) {
                _setPointerField(Text.factory, 0, new Text.Reader(value));
            }

            TextList.Builder initTags(int size) {
                return _initPointerField(TextList.factory, 1, size);
            }

            PrimitiveList.Int.Builder initPrefixes(int size) {
                return _initPointerField(PrimitiveList.Int.factory, 2, size);
            }

            CapnpLocation.Builder initLocation() {
                return _initPointerField(CapnpLocation.FACTORY, 3, 0);
            }

            StructList.Builder<CapnpNeighbor.Builder> initNeighbors(int size) {
                return _initPointerField(CapnpNeighbor.LIST_FACTORY, 4, size);
            }
        }

        static final class Reader extends StructReader {
            Reader(
                    SegmentReader segment,
                    int data,
                    int pointers,
                    int dataSize,
                    short pointerCount,
                    int nestingLimit) {
                super(segment, data, pointers, dataSize, pointerCount, nestingLimit);
            }

            int getAsn() {
                return _getIntField(0);
            }

            boolean getActive() {
                return _getBooleanField(32);
            }

            long getUptimeSec() {
                return _getLongField(1);
            }

            int getRssiDbm() {
                return _getIntField(4);
            }

            double getCpuLoad() {
                return _getDoubleField(3);
            }

            long getSequence() {
                return _getLongField(4);
            }

            Text.Reader getRouterId() {
                return _getPointerField(Text.factory, 0);
            }

            TextList.Reader getTags() {
                return _getPointerField(TextList.factory, 1);
            }

            PrimitiveList.Int.Reader getPrefixes() {
                return _getPointerField(PrimitiveList.Int.factory, 2);
            }

            CapnpLocation.Reader getLocation() {
                return _getPointerField(CapnpLocation.FACTORY, 3);
            }

            StructList.Reader<CapnpNeighbor.Reader> getNeighbors() {
                return _getPointerField(CapnpNeighbor.LIST_FACTORY, 4);
            }
        }
    }

    private static byte[] encodeCapnp(MessageBuilder msg, FlatPeerUpdate p) {
        msg.clearFirstSegment();
        CapnpPeerUpdate.Builder root = msg.initRoot(CapnpPeerUpdate.FACTORY);
        root.setAsn(p.asn);
        root.setActive(p.active);
        root.setUptimeSec(p.uptimeSec);
        root.setRssiDbm(p.rssiDbm);
        root.setCpuLoad(p.cpuLoad);
        root.setSequence(p.sequence);
        root.setRouterId(p.routerId);

        int tCount = p.tags.size();
        TextList.Builder tagsList = root.initTags(tCount);
        for (int i = 0; i < tCount; i++) {
            tagsList.set(i, new Text.Reader(p.tags.get(i)));
        }

        int pCount = p.prefixes.size();
        PrimitiveList.Int.Builder prefList = root.initPrefixes(pCount);
        for (int i = 0; i < pCount; i++) {
            prefList.set(i, p.prefixes.get(i));
        }

        FlatLocation loc = p.location != null ? p.location : new FlatLocation();
        CapnpLocation.Builder locBuilder = root.initLocation();
        locBuilder.setRack(loc.rack);
        locBuilder.setLatitude(loc.latitude);
        locBuilder.setLongitude(loc.longitude);
        locBuilder.setRegion(loc.region);
        locBuilder.setDatacenter(loc.datacenter);
        locBuilder.setCity(loc.city);

        int nCount = p.neighbors.size();
        StructList.Builder<CapnpNeighbor.Builder> neighList = root.initNeighbors(nCount);
        for (int i = 0; i < nCount; i++) {
            FlatNeighbor nb = p.neighbors.get(i);
            CapnpNeighbor.Builder elem = neighList.get(i);
            elem.setPeerAsn(nb.peerAsn);
            elem.setLatencyUs(nb.latencyUs);
            elem.setEstablished(nb.established);
            elem.setRouter(nb.router);
        }

        int byteLen = (int) (Serialize.computeSerializedSizeInWords(msg) * 8L);
        byte[] out = new byte[byteLen];
        try {
            Serialize.write(new ArrayOutputStream(ByteBuffer.wrap(out)), msg);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    private static FlatPeerUpdate decodeCapnp(byte[] raw) {
        try {
            MessageReader msg = Serialize.read(ByteBuffer.wrap(raw));
            CapnpPeerUpdate.Reader root = msg.getRoot(CapnpPeerUpdate.FACTORY);
            FlatPeerUpdate out = new FlatPeerUpdate();
            out.asn = root.getAsn();
            out.routerId = root.getRouterId().toString();
            out.active = root.getActive();
            out.uptimeSec = root.getUptimeSec();
            out.rssiDbm = root.getRssiDbm();
            out.cpuLoad = root.getCpuLoad();

            TextList.Reader tagsReader = root.getTags();
            int tLen = tagsReader.size();
            List<String> tags = new ArrayList<>(tLen);
            for (int i = 0; i < tLen; i++) {
                tags.add(tagsReader.get(i).toString());
            }
            out.tags = tags;

            PrimitiveList.Int.Reader prefReader = root.getPrefixes();
            int pLen = prefReader.size();
            List<Integer> prefs = new ArrayList<>(pLen);
            for (int i = 0; i < pLen; i++) {
                prefs.add(prefReader.get(i));
            }
            out.prefixes = prefs;

            CapnpLocation.Reader locReader = root.getLocation();
            out.location = new FlatLocation(
                locReader.getRegion().toString(),
                locReader.getDatacenter().toString(),
                locReader.getCity().toString(),
                locReader.getRack(),
                locReader.getLatitude(),
                locReader.getLongitude()
            );

            StructList.Reader<CapnpNeighbor.Reader> neighReader = root.getNeighbors();
            int nLen = neighReader.size();
            List<FlatNeighbor> neighs = new ArrayList<>(nLen);
            for (int i = 0; i < nLen; i++) {
                CapnpNeighbor.Reader nb = neighReader.get(i);
                neighs.add(
                    new FlatNeighbor(
                        nb.getPeerAsn(),
                        nb.getRouter().toString(),
                        nb.getLatencyUs(),
                        nb.getEstablished()
                    )
                );
            }
            out.neighbors = neighs;
            out.sequence = root.getSequence();
            return out;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String lookupCapnpCity(byte[] raw) {
        try {
            MessageReader msg = Serialize.read(ByteBuffer.wrap(raw));
            CapnpPeerUpdate.Reader root = msg.getRoot(CapnpPeerUpdate.FACTORY);
            return root.getLocation().getCity().toString();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    // ========================================================================
    // Full 11-Field Checksum Helpers (Preventing Partial-Decode Shortcuts)
    // ========================================================================

    private static long mixLong(long h, long v) {
        long x = h ^ v;
        x ^= (x >>> 33);
        x *= 0xff51afd7ed558ccdL;
        x ^= (x >>> 33);
        return x;
    }

    private static long mixString(long h, String s) {
        if (s == null) {
            return mixLong(h, 0L);
        }
        h = mixLong(h, s.length());
        for (int i = 0, n = s.length(); i < n; i++) {
            h = h * 31L + s.charAt(i);
        }
        return h;
    }

    private static long checksumGenerated(OmniBufPeerUpdate m) {
        long h = 0x9e3779b97f4a7c15L;
        h = mixLong(h, Integer.toUnsignedLong(m.getAsn()));
        h = mixString(h, m.getRouterId());
        h = mixLong(h, m.getActive() ? 1L : 0L);
        h = mixLong(h, m.getUptimeSec());
        h = mixLong(h, m.getRssiDbm());
        h = mixLong(h, Double.doubleToRawLongBits(m.getCpuLoad()));
        List<String> tags = m.getTags();
        h = mixLong(h, tags.size());
        for (int i = 0, n = tags.size(); i < n; i++) {
            h = mixString(h, tags.get(i));
        }
        List<Integer> prefs = m.getPrefixes();
        h = mixLong(h, prefs.size());
        for (int i = 0, n = prefs.size(); i < n; i++) {
            h = mixLong(h, Integer.toUnsignedLong(prefs.get(i)));
        }
        OmniBufLocation loc = m.getLocation();
        if (loc != null) {
            h = mixString(h, loc.getRegion());
            h = mixString(h, loc.getDatacenter());
            h = mixString(h, loc.getCity());
            h = mixLong(h, Integer.toUnsignedLong(loc.getRack()));
            h = mixLong(h, Float.floatToRawIntBits(loc.getLatitude()));
            h = mixLong(h, Float.floatToRawIntBits(loc.getLongitude()));
        }
        List<OmniBufNeighbor> neighs = m.getNeighbors();
        h = mixLong(h, neighs.size());
        for (int i = 0, n = neighs.size(); i < n; i++) {
            OmniBufNeighbor nb = neighs.get(i);
            h = mixLong(h, Integer.toUnsignedLong(nb.getPeerAsn()));
            h = mixString(h, nb.getRouter());
            h = mixLong(h, Integer.toUnsignedLong(nb.getLatencyUs()));
            h = mixLong(h, nb.getEstablished() ? 1L : 0L);
        }
        h = mixLong(h, m.getSequence());
        return h;
    }

    private static long checksumAnnotated(AnnotatedPeerUpdate m) {
        long h = 0x9e3779b97f4a7c15L;
        h = mixLong(h, Integer.toUnsignedLong(m.asn));
        h = mixString(h, m.routerId);
        h = mixLong(h, m.active ? 1L : 0L);
        h = mixLong(h, m.uptimeSec);
        h = mixLong(h, m.rssiDbm);
        h = mixLong(h, Double.doubleToRawLongBits(m.cpuLoad));
        h = mixLong(h, m.tags.size());
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h = mixString(h, m.tags.get(i));
        }
        h = mixLong(h, m.prefixes.size());
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h = mixLong(h, Integer.toUnsignedLong(m.prefixes.get(i)));
        }
        AnnotatedLocation loc = m.location;
        if (loc != null) {
            h = mixString(h, loc.region());
            h = mixString(h, loc.datacenter());
            h = mixString(h, loc.city());
            h = mixLong(h, Integer.toUnsignedLong(loc.rack()));
            h = mixLong(h, Float.floatToRawIntBits(loc.latitude()));
            h = mixLong(h, Float.floatToRawIntBits(loc.longitude()));
        }
        h = mixLong(h, m.neighbors.size());
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            AnnotatedNeighbor nb = m.neighbors.get(i);
            h = mixLong(h, Integer.toUnsignedLong(nb.peerAsn()));
            h = mixString(h, nb.router());
            h = mixLong(h, Integer.toUnsignedLong(nb.latencyUs()));
            h = mixLong(h, nb.established() ? 1L : 0L);
        }
        h = mixLong(h, m.sequence);
        return h;
    }

    private static long checksumProtobuf(PeerUpdate m) {
        long h = 0x9e3779b97f4a7c15L;
        h = mixLong(h, Integer.toUnsignedLong(m.getAsn()));
        h = mixString(h, m.getRouterId());
        h = mixLong(h, m.getActive() ? 1L : 0L);
        h = mixLong(h, m.getUptimeSec());
        h = mixLong(h, m.getRssiDbm());
        h = mixLong(h, Double.doubleToRawLongBits(m.getCpuLoad()));
        int tagCount = m.getTagsCount();
        h = mixLong(h, tagCount);
        for (int i = 0; i < tagCount; i++) {
            h = mixString(h, m.getTags(i));
        }
        int prefCount = m.getPrefixesCount();
        h = mixLong(h, prefCount);
        for (int i = 0; i < prefCount; i++) {
            h = mixLong(h, Integer.toUnsignedLong(m.getPrefixes(i)));
        }
        if (m.hasLocation()) {
            Location loc = m.getLocation();
            h = mixString(h, loc.getRegion());
            h = mixString(h, loc.getDatacenter());
            h = mixString(h, loc.getCity());
            h = mixLong(h, Integer.toUnsignedLong(loc.getRack()));
            h = mixLong(h, Float.floatToRawIntBits(loc.getLatitude()));
            h = mixLong(h, Float.floatToRawIntBits(loc.getLongitude()));
        }
        int neighCount = m.getNeighborsCount();
        h = mixLong(h, neighCount);
        for (int i = 0; i < neighCount; i++) {
            Neighbor nb = m.getNeighbors(i);
            h = mixLong(h, Integer.toUnsignedLong(nb.getPeerAsn()));
            h = mixString(h, nb.getRouter());
            h = mixLong(h, Integer.toUnsignedLong(nb.getLatencyUs()));
            h = mixLong(h, nb.getEstablished() ? 1L : 0L);
        }
        h = mixLong(h, m.getSequence());
        return h;
    }

    private static long checksumFlatBuffers(FlatPeerUpdate m) {
        long h = 0x9e3779b97f4a7c15L;
        h = mixLong(h, Integer.toUnsignedLong(m.asn));
        h = mixString(h, m.routerId);
        h = mixLong(h, m.active ? 1L : 0L);
        h = mixLong(h, m.uptimeSec);
        h = mixLong(h, m.rssiDbm);
        h = mixLong(h, Double.doubleToRawLongBits(m.cpuLoad));
        h = mixLong(h, m.tags.size());
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h = mixString(h, m.tags.get(i));
        }
        h = mixLong(h, m.prefixes.size());
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h = mixLong(h, Integer.toUnsignedLong(m.prefixes.get(i)));
        }
        FlatLocation loc = m.location;
        if (loc != null) {
            h = mixString(h, loc.region);
            h = mixString(h, loc.datacenter);
            h = mixString(h, loc.city);
            h = mixLong(h, Integer.toUnsignedLong(loc.rack));
            h = mixLong(h, Float.floatToRawIntBits(loc.latitude));
            h = mixLong(h, Float.floatToRawIntBits(loc.longitude));
        }
        h = mixLong(h, m.neighbors.size());
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            FlatNeighbor nb = m.neighbors.get(i);
            h = mixLong(h, Integer.toUnsignedLong(nb.peerAsn));
            h = mixString(h, nb.router);
            h = mixLong(h, Integer.toUnsignedLong(nb.latencyUs));
            h = mixLong(h, nb.established ? 1L : 0L);
        }
        h = mixLong(h, m.sequence);
        return h;
    }

    private static long checksumJackson(JacksonPeerUpdate m) {
        long h = 0x9e3779b97f4a7c15L;
        h = mixLong(h, m.asn & 0xFFFF_FFFFL);
        h = mixString(h, m.routerId);
        h = mixLong(h, m.active ? 1L : 0L);
        h = mixLong(h, m.uptimeSec);
        h = mixLong(h, m.rssiDbm);
        h = mixLong(h, Double.doubleToRawLongBits(m.cpuLoad));
        h = mixLong(h, m.tags.size());
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h = mixString(h, m.tags.get(i));
        }
        h = mixLong(h, m.prefixes.size());
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h = mixLong(h, m.prefixes.get(i) & 0xFFFF_FFFFL);
        }
        JacksonLocation loc = m.location;
        if (loc != null) {
            h = mixString(h, loc.region);
            h = mixString(h, loc.datacenter);
            h = mixString(h, loc.city);
            h = mixLong(h, loc.rack & 0xFFFF_FFFFL);
            h = mixLong(h, Float.floatToRawIntBits(loc.latitude));
            h = mixLong(h, Float.floatToRawIntBits(loc.longitude));
        }
        h = mixLong(h, m.neighbors.size());
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            JacksonNeighbor nb = m.neighbors.get(i);
            h = mixLong(h, nb.peerAsn & 0xFFFF_FFFFL);
            h = mixString(h, nb.router);
            h = mixLong(h, nb.latencyUs & 0xFFFF_FFFFL);
            h = mixLong(h, nb.established ? 1L : 0L);
        }
        h = mixLong(h, m.sequence);
        return h;
    }

    private static long checksumAvro(AvroPeerUpdate m) {
        long h = 0x9e3779b97f4a7c15L;
        h = mixLong(h, Integer.toUnsignedLong(m.asn));
        h = mixString(h, m.routerId);
        h = mixLong(h, m.active ? 1L : 0L);
        h = mixLong(h, m.uptimeSec);
        h = mixLong(h, m.rssiDbm);
        h = mixLong(h, Double.doubleToRawLongBits(m.cpuLoad));
        h = mixLong(h, m.tags.size());
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h = mixString(h, m.tags.get(i));
        }
        h = mixLong(h, m.prefixes.size());
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h = mixLong(h, Integer.toUnsignedLong(m.prefixes.get(i)));
        }
        AvroLocation loc = m.location;
        if (loc != null) {
            h = mixString(h, loc.region);
            h = mixString(h, loc.datacenter);
            h = mixString(h, loc.city);
            h = mixLong(h, Integer.toUnsignedLong(loc.rack));
            h = mixLong(h, Float.floatToRawIntBits(loc.latitude));
            h = mixLong(h, Float.floatToRawIntBits(loc.longitude));
        }
        h = mixLong(h, m.neighbors.size());
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            AvroNeighbor nb = m.neighbors.get(i);
            h = mixLong(h, Integer.toUnsignedLong(nb.peerAsn));
            h = mixString(h, nb.router);
            h = mixLong(h, Integer.toUnsignedLong(nb.latencyUs));
            h = mixLong(h, nb.established ? 1L : 0L);
        }
        h = mixLong(h, m.sequence);
        return h;
    }

    private static void assertChecksumEqual(String label, long expected, long got) {
        if (expected != got) {
            throw new IllegalStateException(
                "11-field checksum parity mismatch for " + label
                    + ": expected=0x" + Long.toHexString(expected)
                    + ", got=0x" + Long.toHexString(got)
            );
        }
    }

    // Lightweight anti-DCE digest helpers for the timed decode loop: touches every field and
    // forces materialization of every decoded String without adding per-character hashing overhead.
    private static long touchString(String s) {
        if (s == null) {
            return 0L;
        }
        int n = s.length();
        return n == 0 ? 0L : (n + s.charAt(0));
    }

    private static long digestGenerated(OmniBufPeerUpdate m) {
        long h = Integer.toUnsignedLong(m.getAsn())
            + touchString(m.getRouterId())
            + (m.getActive() ? 1L : 0L)
            + m.getUptimeSec()
            + m.getRssiDbm()
            + Double.doubleToRawLongBits(m.getCpuLoad())
            + m.getSequence();
        List<String> tags = m.getTags();
        for (int i = 0, n = tags.size(); i < n; i++) {
            h += touchString(tags.get(i));
        }
        List<Integer> prefs = m.getPrefixes();
        for (int i = 0, n = prefs.size(); i < n; i++) {
            h += Integer.toUnsignedLong(prefs.get(i));
        }
        OmniBufLocation loc = m.getLocation();
        if (loc != null) {
            h += touchString(loc.getRegion())
                + touchString(loc.getDatacenter())
                + touchString(loc.getCity())
                + Integer.toUnsignedLong(loc.getRack())
                + Float.floatToRawIntBits(loc.getLatitude())
                + Float.floatToRawIntBits(loc.getLongitude());
        }
        List<OmniBufNeighbor> neighs = m.getNeighbors();
        for (int i = 0, n = neighs.size(); i < n; i++) {
            OmniBufNeighbor nb = neighs.get(i);
            h += Integer.toUnsignedLong(nb.getPeerAsn())
                + touchString(nb.getRouter())
                + Integer.toUnsignedLong(nb.getLatencyUs())
                + (nb.getEstablished() ? 1L : 0L);
        }
        return h;
    }

    private static long digestAnnotated(AnnotatedPeerUpdate m) {
        long h = Integer.toUnsignedLong(m.asn)
            + touchString(m.routerId)
            + (m.active ? 1L : 0L)
            + m.uptimeSec
            + m.rssiDbm
            + Double.doubleToRawLongBits(m.cpuLoad)
            + m.sequence;
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h += touchString(m.tags.get(i));
        }
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h += Integer.toUnsignedLong(m.prefixes.get(i));
        }
        AnnotatedLocation loc = m.location;
        if (loc != null) {
            h += touchString(loc.region())
                + touchString(loc.datacenter())
                + touchString(loc.city())
                + Integer.toUnsignedLong(loc.rack())
                + Float.floatToRawIntBits(loc.latitude())
                + Float.floatToRawIntBits(loc.longitude());
        }
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            AnnotatedNeighbor nb = m.neighbors.get(i);
            h += Integer.toUnsignedLong(nb.peerAsn())
                + touchString(nb.router())
                + Integer.toUnsignedLong(nb.latencyUs())
                + (nb.established() ? 1L : 0L);
        }
        return h;
    }

    private static long digestProtobuf(PeerUpdate m) {
        long h = Integer.toUnsignedLong(m.getAsn())
            + touchString(m.getRouterId())
            + (m.getActive() ? 1L : 0L)
            + m.getUptimeSec()
            + m.getRssiDbm()
            + Double.doubleToRawLongBits(m.getCpuLoad())
            + m.getSequence();
        for (int i = 0, n = m.getTagsCount(); i < n; i++) {
            h += touchString(m.getTags(i));
        }
        for (int i = 0, n = m.getPrefixesCount(); i < n; i++) {
            h += Integer.toUnsignedLong(m.getPrefixes(i));
        }
        if (m.hasLocation()) {
            Location loc = m.getLocation();
            h += touchString(loc.getRegion())
                + touchString(loc.getDatacenter())
                + touchString(loc.getCity())
                + Integer.toUnsignedLong(loc.getRack())
                + Float.floatToRawIntBits(loc.getLatitude())
                + Float.floatToRawIntBits(loc.getLongitude());
        }
        for (int i = 0, n = m.getNeighborsCount(); i < n; i++) {
            Neighbor nb = m.getNeighbors(i);
            h += Integer.toUnsignedLong(nb.getPeerAsn())
                + touchString(nb.getRouter())
                + Integer.toUnsignedLong(nb.getLatencyUs())
                + (nb.getEstablished() ? 1L : 0L);
        }
        return h;
    }

    private static long digestFlatBuffers(FlatPeerUpdate m) {
        long h = Integer.toUnsignedLong(m.asn)
            + touchString(m.routerId)
            + (m.active ? 1L : 0L)
            + m.uptimeSec
            + m.rssiDbm
            + Double.doubleToRawLongBits(m.cpuLoad)
            + m.sequence;
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h += touchString(m.tags.get(i));
        }
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h += Integer.toUnsignedLong(m.prefixes.get(i));
        }
        FlatLocation loc = m.location;
        if (loc != null) {
            h += touchString(loc.region)
                + touchString(loc.datacenter)
                + touchString(loc.city)
                + Integer.toUnsignedLong(loc.rack)
                + Float.floatToRawIntBits(loc.latitude)
                + Float.floatToRawIntBits(loc.longitude);
        }
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            FlatNeighbor nb = m.neighbors.get(i);
            h += Integer.toUnsignedLong(nb.peerAsn)
                + touchString(nb.router)
                + Integer.toUnsignedLong(nb.latencyUs)
                + (nb.established ? 1L : 0L);
        }
        return h;
    }

    private static long digestJackson(JacksonPeerUpdate m) {
        long h = (m.asn & 0xFFFF_FFFFL)
            + touchString(m.routerId)
            + (m.active ? 1L : 0L)
            + m.uptimeSec
            + m.rssiDbm
            + Double.doubleToRawLongBits(m.cpuLoad)
            + m.sequence;
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h += touchString(m.tags.get(i));
        }
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h += (m.prefixes.get(i) & 0xFFFF_FFFFL);
        }
        JacksonLocation loc = m.location;
        if (loc != null) {
            h += touchString(loc.region)
                + touchString(loc.datacenter)
                + touchString(loc.city)
                + (loc.rack & 0xFFFF_FFFFL)
                + Float.floatToRawIntBits(loc.latitude)
                + Float.floatToRawIntBits(loc.longitude);
        }
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            JacksonNeighbor nb = m.neighbors.get(i);
            h += (nb.peerAsn & 0xFFFF_FFFFL)
                + touchString(nb.router)
                + (nb.latencyUs & 0xFFFF_FFFFL)
                + (nb.established ? 1L : 0L);
        }
        return h;
    }

    private static long digestAvro(AvroPeerUpdate m) {
        long h = Integer.toUnsignedLong(m.asn)
            + touchString(m.routerId)
            + (m.active ? 1L : 0L)
            + m.uptimeSec
            + m.rssiDbm
            + Double.doubleToRawLongBits(m.cpuLoad)
            + m.sequence;
        for (int i = 0, n = m.tags.size(); i < n; i++) {
            h += touchString(m.tags.get(i));
        }
        for (int i = 0, n = m.prefixes.size(); i < n; i++) {
            h += Integer.toUnsignedLong(m.prefixes.get(i));
        }
        AvroLocation loc = m.location;
        if (loc != null) {
            h += touchString(loc.region)
                + touchString(loc.datacenter)
                + touchString(loc.city)
                + Integer.toUnsignedLong(loc.rack)
                + Float.floatToRawIntBits(loc.latitude)
                + Float.floatToRawIntBits(loc.longitude);
        }
        for (int i = 0, n = m.neighbors.size(); i < n; i++) {
            AvroNeighbor nb = m.neighbors.get(i);
            h += Integer.toUnsignedLong(nb.peerAsn)
                + touchString(nb.router)
                + Integer.toUnsignedLong(nb.latencyUs)
                + (nb.established ? 1L : 0L);
        }
        return h;
    }

    // ========================================================================
    // Benchmark JSON Output Schema (matching testdata/benchmarks.json)
    // ========================================================================

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BenchmarkResultEntry(
        String name,
        long nsPerOp,
        long opsPerSec,
        Integer wireBytes,
        Boolean highlight,
        Boolean baseline
    ) {}

    public record BenchmarkCategory(
        String id,
        String title,
        String unit,
        List<BenchmarkResultEntry> results
    ) {}

    public record BenchmarkReport(
        String language,
        String runtime,
        String platform,
        String arch,
        String cpu,
        String workload,
        List<BenchmarkCategory> categories
    ) {}

    // ========================================================================
    // Sample Builders (Canonical, Large Embedded >16 KiB, and 32-Neighbor)
    // ========================================================================

    private static final List<Integer> SAMPLE_PREFIXES_U32 = List.of(
        167_772_160,
        172_032_000,
        (int) 3_232_235_520L,
        (int) 2_886_729_728L,
        134_744_072,
        134_743_040
    );

    private static final List<Long> SAMPLE_PREFIXES_LONG = List.of(
        167_772_160L,
        172_032_000L,
        3_232_235_520L,
        2_886_729_728L,
        134_744_072L,
        134_743_040L
    );

    private static OmniBufPeerUpdate buildGeneratedSample(
            String dcOverride, String firstNeighborRouterOverride, int neighborRepeat) {
        List<OmniBufNeighbor> baseNeighbors = List.of(
            new OmniBufNeighbor()
                .setPeerAsn(3356)
                .setRouter(firstNeighborRouterOverride != null ? firstNeighborRouterOverride : "ae0.fra1.level3.net")
                .setLatencyUs(850)
                .setEstablished(true),
            new OmniBufNeighbor()
                .setPeerAsn(1299)
                .setRouter("ffm-b5-link.telia.net")
                .setLatencyUs(920)
                .setEstablished(true),
            new OmniBufNeighbor()
                .setPeerAsn(174)
                .setRouter("be2040.ccr41.fra03.atlas.cogentco.com")
                .setLatencyUs(1120)
                .setEstablished(true),
            new OmniBufNeighbor()
                .setPeerAsn(2914)
                .setRouter("ae-12.r24.frnkge08.de.bb.gin.ntt.net")
                .setLatencyUs(980)
                .setEstablished(false)
        );
        List<OmniBufNeighbor> neighbors = new ArrayList<>(baseNeighbors.size() * neighborRepeat);
        for (int r = 0; r < neighborRepeat; r++) {
            neighbors.addAll(baseNeighbors);
        }
        return new OmniBufPeerUpdate()
            .setAsn(64512)
            .setRouterId("edge-rtr-fra01.core.backbone.net")
            .setActive(true)
            .setUptimeSec(1_849_203L)
            .setRssiDbm(-62)
            .setCpuLoad(0.42875d)
            .setTags(new ArrayList<>(List.of("tier1", "ebgp", "eu-central", "ixp-de-cix")))
            .setPrefixes(new IntArrayList(SAMPLE_PREFIXES_U32))
            .setLocation(
                new OmniBufLocation()
                    .setRegion("eu-central-1")
                    .setDatacenter(dcOverride != null ? dcOverride : "FRA-Equinix-FR5")
                    .setCity("Frankfurt")
                    .setRack(42)
                    .setLatitude(50.1109f)
                    .setLongitude(8.6821f)
            )
            .setNeighbors(neighbors)
            .setSequence(INITIAL_SEQ);
    }

    private static AnnotatedPeerUpdate buildAnnotatedSample(
            String dcOverride, String firstNeighborRouterOverride, int neighborRepeat) {
        List<AnnotatedNeighbor> baseNeighbors = List.of(
            new AnnotatedNeighbor(
                3356,
                firstNeighborRouterOverride != null ? firstNeighborRouterOverride : "ae0.fra1.level3.net",
                850,
                true
            ),
            new AnnotatedNeighbor(1299, "ffm-b5-link.telia.net", 920, true),
            new AnnotatedNeighbor(174, "be2040.ccr41.fra03.atlas.cogentco.com", 1120, true),
            new AnnotatedNeighbor(2914, "ae-12.r24.frnkge08.de.bb.gin.ntt.net", 980, false)
        );
        List<AnnotatedNeighbor> neighbors = new ArrayList<>(baseNeighbors.size() * neighborRepeat);
        for (int r = 0; r < neighborRepeat; r++) {
            neighbors.addAll(baseNeighbors);
        }
        AnnotatedPeerUpdate msg = new AnnotatedPeerUpdate();
        msg.asn = 64512;
        msg.routerId = "edge-rtr-fra01.core.backbone.net";
        msg.active = true;
        msg.uptimeSec = 1_849_203L;
        msg.rssiDbm = -62;
        msg.cpuLoad = 0.42875d;
        msg.tags = new ArrayList<>(List.of("tier1", "ebgp", "eu-central", "ixp-de-cix"));
        msg.prefixes = new ArrayList<>(SAMPLE_PREFIXES_U32);
        msg.location = new AnnotatedLocation(
            "eu-central-1",
            dcOverride != null ? dcOverride : "FRA-Equinix-FR5",
            "Frankfurt",
            42,
            50.1109f,
            8.6821f
        );
        msg.neighbors = neighbors;
        msg.sequence = INITIAL_SEQ;
        return msg;
    }

    private static PeerUpdate buildProtobufSample(
            String dcOverride, String firstNeighborRouterOverride, int neighborRepeat) {
        List<Neighbor> baseNeighbors = List.of(
            Neighbor.newBuilder()
                .setPeerAsn(3356)
                .setRouter(firstNeighborRouterOverride != null ? firstNeighborRouterOverride : "ae0.fra1.level3.net")
                .setLatencyUs(850)
                .setEstablished(true)
                .build(),
            Neighbor.newBuilder()
                .setPeerAsn(1299)
                .setRouter("ffm-b5-link.telia.net")
                .setLatencyUs(920)
                .setEstablished(true)
                .build(),
            Neighbor.newBuilder()
                .setPeerAsn(174)
                .setRouter("be2040.ccr41.fra03.atlas.cogentco.com")
                .setLatencyUs(1120)
                .setEstablished(true)
                .build(),
            Neighbor.newBuilder()
                .setPeerAsn(2914)
                .setRouter("ae-12.r24.frnkge08.de.bb.gin.ntt.net")
                .setLatencyUs(980)
                .setEstablished(false)
                .build()
        );
        PeerUpdate.Builder builder = PeerUpdate.newBuilder()
            .setAsn(64512)
            .setRouterId("edge-rtr-fra01.core.backbone.net")
            .setActive(true)
            .setUptimeSec(1_849_203L)
            .setRssiDbm(-62)
            .setCpuLoad(0.42875d)
            .addAllTags(List.of("tier1", "ebgp", "eu-central", "ixp-de-cix"))
            .addAllPrefixes(SAMPLE_PREFIXES_U32)
            .setLocation(
                Location.newBuilder()
                    .setRegion("eu-central-1")
                    .setDatacenter(dcOverride != null ? dcOverride : "FRA-Equinix-FR5")
                    .setCity("Frankfurt")
                    .setRack(42)
                    .setLatitude(50.1109f)
                    .setLongitude(8.6821f)
                    .build()
            )
            .setSequence(INITIAL_SEQ);
        for (int r = 0; r < neighborRepeat; r++) {
            builder.addAllNeighbors(baseNeighbors);
        }
        return builder.build();
    }

    private static FlatPeerUpdate buildFlatSample(
            String dcOverride, String firstNeighborRouterOverride, int neighborRepeat) {
        List<FlatNeighbor> baseNeighbors = List.of(
            new FlatNeighbor(
                3356,
                firstNeighborRouterOverride != null ? firstNeighborRouterOverride : "ae0.fra1.level3.net",
                850,
                true
            ),
            new FlatNeighbor(1299, "ffm-b5-link.telia.net", 920, true),
            new FlatNeighbor(174, "be2040.ccr41.fra03.atlas.cogentco.com", 1120, true),
            new FlatNeighbor(2914, "ae-12.r24.frnkge08.de.bb.gin.ntt.net", 980, false)
        );
        List<FlatNeighbor> neighbors = new ArrayList<>(baseNeighbors.size() * neighborRepeat);
        for (int r = 0; r < neighborRepeat; r++) {
            for (FlatNeighbor nb : baseNeighbors) {
                neighbors.add(new FlatNeighbor(nb.peerAsn, nb.router, nb.latencyUs, nb.established));
            }
        }
        FlatPeerUpdate msg = new FlatPeerUpdate();
        msg.asn = 64512;
        msg.routerId = "edge-rtr-fra01.core.backbone.net";
        msg.active = true;
        msg.uptimeSec = 1_849_203L;
        msg.rssiDbm = -62;
        msg.cpuLoad = 0.42875d;
        msg.tags = new ArrayList<>(List.of("tier1", "ebgp", "eu-central", "ixp-de-cix"));
        msg.prefixes = new ArrayList<>(SAMPLE_PREFIXES_U32);
        msg.location = new FlatLocation(
            "eu-central-1",
            dcOverride != null ? dcOverride : "FRA-Equinix-FR5",
            "Frankfurt",
            42,
            50.1109f,
            8.6821f
        );
        msg.neighbors = neighbors;
        msg.sequence = INITIAL_SEQ;
        return msg;
    }

    private static JacksonPeerUpdate buildJacksonSample(
            String dcOverride, String firstNeighborRouterOverride, int neighborRepeat) {
        List<JacksonNeighbor> baseNeighbors = List.of(
            new JacksonNeighbor(
                3356L,
                firstNeighborRouterOverride != null ? firstNeighborRouterOverride : "ae0.fra1.level3.net",
                850L,
                true
            ),
            new JacksonNeighbor(1299L, "ffm-b5-link.telia.net", 920L, true),
            new JacksonNeighbor(174L, "be2040.ccr41.fra03.atlas.cogentco.com", 1120L, true),
            new JacksonNeighbor(2914L, "ae-12.r24.frnkge08.de.bb.gin.ntt.net", 980L, false)
        );
        List<JacksonNeighbor> neighbors = new ArrayList<>(baseNeighbors.size() * neighborRepeat);
        for (int r = 0; r < neighborRepeat; r++) {
            for (JacksonNeighbor nb : baseNeighbors) {
                neighbors.add(new JacksonNeighbor(nb.peerAsn, nb.router, nb.latencyUs, nb.established));
            }
        }
        JacksonPeerUpdate msg = new JacksonPeerUpdate();
        msg.asn = 64512L;
        msg.routerId = "edge-rtr-fra01.core.backbone.net";
        msg.active = true;
        msg.uptimeSec = 1_849_203L;
        msg.rssiDbm = -62;
        msg.cpuLoad = 0.42875d;
        msg.tags = List.of("tier1", "ebgp", "eu-central", "ixp-de-cix");
        msg.prefixes = SAMPLE_PREFIXES_LONG;
        msg.location = new JacksonLocation(
            "eu-central-1",
            dcOverride != null ? dcOverride : "FRA-Equinix-FR5",
            "Frankfurt",
            42L,
            50.1109f,
            8.6821f
        );
        msg.neighbors = neighbors;
        msg.sequence = INITIAL_SEQ;
        return msg;
    }

    private static AvroPeerUpdate buildAvroSample(
            String dcOverride, String firstNeighborRouterOverride, int neighborRepeat) {
        List<AvroNeighbor> baseNeighbors = List.of(
            new AvroNeighbor(
                3356,
                firstNeighborRouterOverride != null ? firstNeighborRouterOverride : "ae0.fra1.level3.net",
                850,
                true
            ),
            new AvroNeighbor(1299, "ffm-b5-link.telia.net", 920, true),
            new AvroNeighbor(174, "be2040.ccr41.fra03.atlas.cogentco.com", 1120, true),
            new AvroNeighbor(2914, "ae-12.r24.frnkge08.de.bb.gin.ntt.net", 980, false)
        );
        List<AvroNeighbor> neighbors = new ArrayList<>(baseNeighbors.size() * neighborRepeat);
        for (int r = 0; r < neighborRepeat; r++) {
            for (AvroNeighbor nb : baseNeighbors) {
                neighbors.add(new AvroNeighbor(nb.peerAsn, nb.router, nb.latencyUs, nb.established));
            }
        }
        AvroPeerUpdate msg = new AvroPeerUpdate();
        msg.asn = 64512;
        msg.routerId = "edge-rtr-fra01.core.backbone.net";
        msg.active = true;
        msg.uptimeSec = 1_849_203L;
        msg.rssiDbm = -62;
        msg.cpuLoad = 0.42875d;
        msg.tags = new ArrayList<>(List.of("tier1", "ebgp", "eu-central", "ixp-de-cix"));
        msg.prefixes = new ArrayList<>(SAMPLE_PREFIXES_U32);
        msg.location = new AvroLocation(
            "eu-central-1",
            dcOverride != null ? dcOverride : "FRA-Equinix-FR5",
            "Frankfurt",
            42,
            50.1109f,
            8.6821f
        );
        msg.neighbors = neighbors;
        msg.sequence = INITIAL_SEQ;
        return msg;
    }

    // ========================================================================
    // Harness & Environment Detection
    // ========================================================================

    private static BenchmarkResultEntry runBenchmark(
            String name,
            Integer wireBytes,
            boolean highlight,
            boolean baseline,
            boolean smokeMode,
            LongSupplier op) {
        long warmupNanos = smokeMode ? SMOKE_WARMUP_NANOS : FULL_WARMUP_NANOS;
        long measureNanos = smokeMode ? SMOKE_MEASURE_NANOS : FULL_MEASURE_NANOS;
        int warmupInner = smokeMode ? 8 : 256;

        // Phase 1: JVM C2 JIT warmup
        long warmupAcc = 0L;
        long warmupDeadline = System.nanoTime() + warmupNanos;
        while (System.nanoTime() < warmupDeadline) {
            for (int i = 0; i < warmupInner; i++) {
                warmupAcc ^= op.getAsLong();
            }
        }
        SINK ^= warmupAcc;

        // Calibrate batch size so System.nanoTime() overhead is negligible
        long calStart = System.nanoTime();
        long calAcc = 0L;
        int calOps = smokeMode ? 8 : 256;
        for (int i = 0; i < calOps; i++) {
            calAcc ^= op.getAsLong();
        }
        long calElapsed = Math.max(1L, System.nanoTime() - calStart);
        SINK ^= calAcc;
        long targetBatchNs = smokeMode ? 500_000L : 10_000_000L;
        int batchSize = (int) Math.clamp((targetBatchNs * calOps) / calElapsed, 1L, 16_384L);

        // Phase 2: Timed measurement
        long totalOps = 0L;
        long acc = 0L;
        long start = System.nanoTime();
        long elapsed;
        do {
            for (int i = 0; i < batchSize; i++) {
                acc ^= op.getAsLong();
            }
            totalOps += batchSize;
            elapsed = System.nanoTime() - start;
        } while (elapsed < measureNanos);
        SINK ^= acc;

        double exactNs = (double) elapsed / (double) totalOps;
        long nsPerOp = Math.max(1L, Math.round(exactNs));
        long opsPerSec = Math.round(1_000_000_000.0d / exactNs);

        return new BenchmarkResultEntry(
            name,
            nsPerOp,
            opsPerSec,
            wireBytes,
            highlight ? Boolean.TRUE : null,
            baseline ? Boolean.TRUE : null
        );
    }

    private static List<BenchmarkResultEntry> sortResults(List<BenchmarkResultEntry> raw) {
        List<BenchmarkResultEntry> copy = new ArrayList<>(raw);
        copy.sort(Comparator.comparingLong(BenchmarkResultEntry::nsPerOp));
        return copy;
    }

    private static void printCategoryTable(BenchmarkCategory category) {
        System.out.println();
        System.out.println("### " + category.title());
        boolean showBytes = category.results().stream().anyMatch(r -> r.wireBytes() != null);
        if (showBytes) {
            System.out.printf(
                Locale.ROOT,
                "  %-28s %12s %16s %12s%n",
                "Codec",
                "ns/op",
                "ops/sec",
                "Wire Bytes"
            );
            System.out.println("  " + "-".repeat(72));
            for (BenchmarkResultEntry r : category.results()) {
                System.out.printf(
                    Locale.ROOT,
                    "  %-28s %,12d %,16d %10d B%n",
                    r.name(),
                    r.nsPerOp(),
                    r.opsPerSec(),
                    r.wireBytes()
                );
            }
        } else {
            System.out.printf(
                Locale.ROOT,
                "  %-28s %12s %16s%n",
                "Codec",
                "ns/op",
                "ops/sec"
            );
            System.out.println("  " + "-".repeat(58));
            for (BenchmarkResultEntry r : category.results()) {
                System.out.printf(
                    Locale.ROOT,
                    "  %-28s %,12d %,16d%n",
                    r.name(),
                    r.nsPerOp(),
                    r.opsPerSec()
                );
            }
        }
    }

    private static String detectPlatform() {
        String os = System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) {
            return "darwin";
        }
        if (os.contains("linux")) {
            return "linux";
        }
        if (os.contains("win")) {
            return "windows";
        }
        return os;
    }

    private static String detectArch() {
        String arch = System.getProperty("os.arch", "unknown").toLowerCase(Locale.ROOT);
        if (arch.equals("aarch64") || arch.equals("arm64")) {
            return "arm64";
        }
        if (arch.equals("x86_64") || arch.equals("amd64")) {
            return "amd64";
        }
        return arch;
    }

    private static String detectCpuModel(String platform, String arch) {
        if ("darwin".equals(platform)) {
            try {
                Process proc = new ProcessBuilder("sysctl", "-n", "machdep.cpu.brand_string")
                    .redirectErrorStream(true)
                    .start();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line = reader.readLine();
                    proc.waitFor();
                    if (line != null && !line.isBlank()) {
                        return line.trim();
                    }
                }
            } catch (Exception ignored) {
                // Fall back below
            }
        } else if ("linux".equals(platform)) {
            try {
                Path cpuInfo = Path.of("/proc/cpuinfo");
                if (Files.isReadable(cpuInfo)) {
                    for (String line : Files.readAllLines(cpuInfo, StandardCharsets.UTF_8)) {
                        if (line.startsWith("model name")) {
                            int idx = line.indexOf(':');
                            if (idx >= 0) {
                                return line.substring(idx + 1).trim();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Fall back below
            }
        }
        return arch;
    }

    public static void main(String[] args) throws Exception {
        boolean smokeMode = Arrays.asList(args).contains("--smoke");

        // --------------------------------------------------------------------
        // Canonical 11-Field PeerUpdate Setup & Parity Verification
        // --------------------------------------------------------------------
        OmniBufPeerUpdate genSample = buildGeneratedSample(null, null, 1);
        AnnotatedPeerUpdate annotatedSample = buildAnnotatedSample(null, null, 1);
        PeerUpdate protoSample = buildProtobufSample(null, null, 1);
        FlatPeerUpdate flatSample = buildFlatSample(null, null, 1);
        AvroPeerUpdate avroSample = buildAvroSample(null, null, 1);
        JacksonPeerUpdate jacksonSample = buildJacksonSample(null, null, 1);

        ObjectMapper jsonMapper = new ObjectMapper();
        ObjectMapper msgpackMapper = new ObjectMapper(new MessagePackFactory());
        FlatBufferBuilder fbBuilder = new FlatBufferBuilder(1024);
        AvroCodec avroCodec = new AvroCodec(1024);
        MessageBuilder capnpBuilder =
            new MessageBuilder(ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN));

        byte[] omnibufBytes = PeerUpdateOmniBuf.marshal(genSample);
        byte[] annotatedBytes = OmniBufMapper.marshal(annotatedSample);
        byte[] omniProtoBytes = OmniBufProtobuf.marshal(protoSample);
        byte[] protoBytes = protoSample.toByteArray();
        byte[] flatBytes = encodeFlatBuffers(fbBuilder, flatSample);
        byte[] avroBytes = avroCodec.encode(avroSample);
        byte[] capnpBytes = encodeCapnp(capnpBuilder, flatSample);
        byte[] msgpackBytes = msgpackMapper.writeValueAsBytes(jacksonSample);
        byte[] jsonBytes = jsonMapper.writeValueAsBytes(jacksonSample);

        if (omnibufBytes.length != 366) {
            throw new IllegalStateException("Expected OmniBuf PeerUpdate size 366B, got " + omnibufBytes.length);
        }
        if (!Arrays.equals(omnibufBytes, annotatedBytes) || !Arrays.equals(omnibufBytes, omniProtoBytes)) {
            throw new IllegalStateException("OmniBuf tiers did not produce bit-identical 366B output");
        }
        if (protoBytes.length != 341) {
            throw new IllegalStateException("Expected Protobuf PeerUpdate size 341B, got " + protoBytes.length);
        }
        if (flatBytes.length != 600) {
            throw new IllegalStateException("Expected FlatBuffers PeerUpdate size 600B, got " + flatBytes.length);
        }
        if (avroBytes.length != 313) {
            throw new IllegalStateException("Expected Avro PeerUpdate size 313B, got " + avroBytes.length);
        }
        if (capnpBytes.length != 560) {
            throw new IllegalStateException("Expected Cap'n Proto PeerUpdate size 560B, got " + capnpBytes.length);
        }

        // Upfront 11-field decode checksum parity assertion across all codecs
        long canonicalChecksum = checksumGenerated(PeerUpdateOmniBuf.unmarshal(omnibufBytes));
        assertChecksumEqual(
            "OmniBuf (@OmniBufField)",
            canonicalChecksum,
            checksumAnnotated(OmniBufMapper.unmarshal(annotatedBytes, AnnotatedPeerUpdate.class))
        );
        assertChecksumEqual(
            "OmniBuf (Protobuf)",
            canonicalChecksum,
            checksumProtobuf(OmniBufProtobuf.unmarshal(omniProtoBytes, PeerUpdate.getDefaultInstance()))
        );
        assertChecksumEqual(
            "Protobuf (protobuf-java)",
            canonicalChecksum,
            checksumProtobuf(PeerUpdate.parseFrom(protoBytes))
        );
        assertChecksumEqual(
            "FlatBuffers",
            canonicalChecksum,
            checksumFlatBuffers(decodeFlatBuffers(flatBytes))
        );
        assertChecksumEqual(
            "Avro (Raw Binary)",
            canonicalChecksum,
            checksumAvro(avroCodec.decode(avroBytes))
        );
        assertChecksumEqual(
            "Cap'n Proto",
            canonicalChecksum,
            checksumFlatBuffers(decodeCapnp(capnpBytes))
        );
        assertChecksumEqual(
            "MessagePack (Jackson)",
            canonicalChecksum,
            checksumJackson(msgpackMapper.readValue(msgpackBytes, JacksonPeerUpdate.class))
        );
        assertChecksumEqual(
            "JSON (Jackson)",
            canonicalChecksum,
            checksumJackson(jsonMapper.readValue(jsonBytes, JacksonPeerUpdate.class))
        );
        if (!"Frankfurt".equals(lookupFlatBuffersCity(flatBytes))) {
            throw new IllegalStateException("FlatBuffers zero-copy city lookup mismatch");
        }
        if (!"Frankfurt".equals(avroCodec.lookupCity(avroBytes))) {
            throw new IllegalStateException("Avro city lookup mismatch");
        }
        if (!"Frankfurt".equals(lookupCapnpCity(capnpBytes))) {
            throw new IllegalStateException("Cap'n Proto zero-copy city lookup mismatch");
        }

        // Upfront mutate_sequence parity assertion across all codecs
        {
            OpaquePeerUpdate opView = new OpaquePeerUpdate(omnibufBytes);
            OpaqueLocation opLoc = opView.getLocation();
            if (opLoc != null && "Frankfurt".equals(opLoc.getCity())) {
                opView.setSequence(opView.getSequence() + 1L);
            }
            byte[] opMutBytes = opView.marshal();
            OmniBufPeerUpdate opMutDecoded = PeerUpdateOmniBuf.unmarshal(opMutBytes);
            if (opMutDecoded.getSequence() != INITIAL_SEQ + 1L) {
                throw new IllegalStateException("Opaque mutate_sequence failed");
            }
            long expectedMutChecksum = checksumGenerated(opMutDecoded);

            FlatPeerUpdate fm = decodeFlatBuffers(flatBytes);
            if (fm.location != null && "Frankfurt".equals(fm.location.city)) {
                fm.sequence = fm.sequence + 1L;
            }
            assertChecksumEqual(
                "FlatBuffers mutate_sequence",
                expectedMutChecksum,
                checksumFlatBuffers(decodeFlatBuffers(encodeFlatBuffers(fbBuilder, fm)))
            );

            AvroPeerUpdate am = avroCodec.decode(avroBytes);
            if (am.location != null && "Frankfurt".equals(am.location.city)) {
                am.sequence = am.sequence + 1L;
            }
            assertChecksumEqual(
                "Avro mutate_sequence",
                expectedMutChecksum,
                checksumAvro(avroCodec.decode(avroCodec.encode(am)))
            );

            FlatPeerUpdate cm = decodeCapnp(capnpBytes);
            if (cm.location != null && "Frankfurt".equals(cm.location.city)) {
                cm.sequence = cm.sequence + 1L;
            }
            assertChecksumEqual(
                "Cap'n Proto mutate_sequence",
                expectedMutChecksum,
                checksumFlatBuffers(decodeCapnp(encodeCapnp(capnpBuilder, cm)))
            );

            PeerUpdate pm = PeerUpdate.parseFrom(protoBytes);
            PeerUpdate.Builder pb = pm.toBuilder();
            if ("Frankfurt".equals(pm.getLocation().getCity())) {
                pb.setSequence(pm.getSequence() + 1L);
            }
            assertChecksumEqual(
                "Protobuf mutate_sequence",
                expectedMutChecksum,
                checksumProtobuf(PeerUpdate.parseFrom(pb.build().toByteArray()))
            );

            JacksonPeerUpdate mm = msgpackMapper.readValue(msgpackBytes, JacksonPeerUpdate.class);
            if (mm.location != null && "Frankfurt".equals(mm.location.city)) {
                mm.sequence = mm.sequence + 1L;
            }
            assertChecksumEqual(
                "MessagePack mutate_sequence",
                expectedMutChecksum,
                checksumJackson(msgpackMapper.readValue(msgpackMapper.writeValueAsBytes(mm), JacksonPeerUpdate.class))
            );

            JacksonPeerUpdate jm = jsonMapper.readValue(jsonBytes, JacksonPeerUpdate.class);
            if (jm.location != null && "Frankfurt".equals(jm.location.city)) {
                jm.sequence = jm.sequence + 1L;
            }
            assertChecksumEqual(
                "JSON mutate_sequence",
                expectedMutChecksum,
                checksumJackson(jsonMapper.readValue(jsonMapper.writeValueAsBytes(jm), JacksonPeerUpdate.class))
            );
        }

        // --------------------------------------------------------------------
        // Stress Category 5 Setup: Large Embedded Message Encode (>16 KiB)
        // --------------------------------------------------------------------
        String largeDc = "d".repeat(LARGE_DC_BYTES);
        String largeRouter = "n".repeat(LARGE_ROUTER_BYTES);

        OmniBufPeerUpdate largeGenSample = buildGeneratedSample(largeDc, largeRouter, 1);
        AnnotatedPeerUpdate largeAnnotatedSample = buildAnnotatedSample(largeDc, largeRouter, 1);
        PeerUpdate largeProtoSample = buildProtobufSample(largeDc, largeRouter, 1);
        FlatPeerUpdate largeFlatSample = buildFlatSample(largeDc, largeRouter, 1);
        AvroPeerUpdate largeAvroSample = buildAvroSample(largeDc, largeRouter, 1);
        JacksonPeerUpdate largeJacksonSample = buildJacksonSample(largeDc, largeRouter, 1);
        FlatBufferBuilder largeFbBuilder = new FlatBufferBuilder(65_536);
        AvroCodec largeAvroCodec = new AvroCodec(65_536);
        MessageBuilder largeCapnpBuilder =
            new MessageBuilder(ByteBuffer.allocate(65_536).order(ByteOrder.LITTLE_ENDIAN));

        byte[] largeOmnibufBytes = PeerUpdateOmniBuf.marshal(largeGenSample);
        byte[] largeAnnotatedBytes = OmniBufMapper.marshal(largeAnnotatedSample);
        byte[] largeOmniProtoBytes = OmniBufProtobuf.marshal(largeProtoSample);
        byte[] largeProtoBytes = largeProtoSample.toByteArray();
        byte[] largeFlatBytes = encodeFlatBuffers(largeFbBuilder, largeFlatSample);
        byte[] largeAvroBytes = largeAvroCodec.encode(largeAvroSample);
        byte[] largeCapnpBytes = encodeCapnp(largeCapnpBuilder, largeFlatSample);
        byte[] largeMsgpackBytes = msgpackMapper.writeValueAsBytes(largeJacksonSample);
        byte[] largeJsonBytes = jsonMapper.writeValueAsBytes(largeJacksonSample);

        if (largeOmnibufBytes.length != 39_256
                || !Arrays.equals(largeOmnibufBytes, largeAnnotatedBytes)
                || !Arrays.equals(largeOmnibufBytes, largeOmniProtoBytes)) {
            throw new IllegalStateException(
                "Large nested OmniBuf wire output mismatch: length=" + largeOmnibufBytes.length
            );
        }
        long largeChecksum = checksumGenerated(PeerUpdateOmniBuf.unmarshal(largeOmnibufBytes));
        assertChecksumEqual(
            "Large FlatBuffers",
            largeChecksum,
            checksumFlatBuffers(decodeFlatBuffers(largeFlatBytes))
        );
        assertChecksumEqual(
            "Large Avro",
            largeChecksum,
            checksumAvro(largeAvroCodec.decode(largeAvroBytes))
        );
        assertChecksumEqual(
            "Large Cap'n Proto",
            largeChecksum,
            checksumFlatBuffers(decodeCapnp(largeCapnpBytes))
        );
        assertChecksumEqual(
            "Large Protobuf",
            largeChecksum,
            checksumProtobuf(PeerUpdate.parseFrom(largeProtoBytes))
        );

        // --------------------------------------------------------------------
        // Stress Category 6 Setup: Embedded Message Growth (32 Neighbors)
        // --------------------------------------------------------------------
        OmniBufPeerUpdate manyGenSample = buildGeneratedSample(null, null, 8);
        PeerUpdate manyProtoSample = buildProtobufSample(null, null, 8);
        FlatPeerUpdate manyFlatSample = buildFlatSample(null, null, 8);
        AvroPeerUpdate manyAvroSample = buildAvroSample(null, null, 8);
        JacksonPeerUpdate manyJacksonSample = buildJacksonSample(null, null, 8);
        FlatBufferBuilder growFbBuilder = new FlatBufferBuilder(32_768);
        AvroCodec growAvroCodec = new AvroCodec(32_768);
        MessageBuilder growCapnpBuilder =
            new MessageBuilder(ByteBuffer.allocate(32_768).order(ByteOrder.LITTLE_ENDIAN));

        byte[] manyOmnibufBytes = PeerUpdateOmniBuf.marshal(manyGenSample);
        byte[] manyProtoBytes = manyProtoSample.toByteArray();
        byte[] manyFlatBytes = encodeFlatBuffers(growFbBuilder, manyFlatSample);
        byte[] manyAvroBytes = growAvroCodec.encode(manyAvroSample);
        byte[] manyCapnpBytes = encodeCapnp(growCapnpBuilder, manyFlatSample);
        byte[] manyMsgpackBytes = msgpackMapper.writeValueAsBytes(manyJacksonSample);
        byte[] manyJsonBytes = jsonMapper.writeValueAsBytes(manyJacksonSample);

        {
            OpaquePeerUpdate growView = new OpaquePeerUpdate(manyOmnibufBytes);
            OpaqueLocation growLoc = growView.getLocation();
            if (growLoc != null && "Frankfurt".equals(growLoc.getCity())) {
                growView.setLocation(
                    new OmniBufLocation()
                        .setRegion(growLoc.getRegion())
                        .setDatacenter(largeDc)
                        .setCity(growLoc.getCity())
                        .setRack(growLoc.getRack())
                        .setLatitude(growLoc.getLatitude())
                        .setLongitude(growLoc.getLongitude())
                );
            }
            OmniBufPeerUpdate grownDecoded = PeerUpdateOmniBuf.unmarshal(growView.marshal());
            if (grownDecoded.getNeighbors().size() != 32
                    || grownDecoded.getLocation().getDatacenter().length() != LARGE_DC_BYTES) {
                throw new IllegalStateException("Opaque mutate_embedded_grow parity check failed");
            }
            long expectedGrowChecksum = checksumGenerated(grownDecoded);

            FlatPeerUpdate fg = decodeFlatBuffers(manyFlatBytes);
            if (fg.location != null && "Frankfurt".equals(fg.location.city)) {
                fg.location.datacenter = largeDc;
            }
            assertChecksumEqual(
                "FlatBuffers mutate_embedded_grow",
                expectedGrowChecksum,
                checksumFlatBuffers(decodeFlatBuffers(encodeFlatBuffers(growFbBuilder, fg)))
            );

            AvroPeerUpdate ag = growAvroCodec.decode(manyAvroBytes);
            if (ag.location != null && "Frankfurt".equals(ag.location.city)) {
                ag.location.datacenter = largeDc;
            }
            assertChecksumEqual(
                "Avro mutate_embedded_grow",
                expectedGrowChecksum,
                checksumAvro(growAvroCodec.decode(growAvroCodec.encode(ag)))
            );

            FlatPeerUpdate cg = decodeCapnp(manyCapnpBytes);
            if (cg.location != null && "Frankfurt".equals(cg.location.city)) {
                cg.location.datacenter = largeDc;
            }
            assertChecksumEqual(
                "Cap'n Proto mutate_embedded_grow",
                expectedGrowChecksum,
                checksumFlatBuffers(decodeCapnp(encodeCapnp(growCapnpBuilder, cg)))
            );

            PeerUpdate pg = PeerUpdate.parseFrom(manyProtoBytes);
            PeerUpdate.Builder pgb = pg.toBuilder();
            if ("Frankfurt".equals(pg.getLocation().getCity())) {
                pgb.setLocation(pg.getLocation().toBuilder().setDatacenter(largeDc).build());
            }
            assertChecksumEqual(
                "Protobuf mutate_embedded_grow",
                expectedGrowChecksum,
                checksumProtobuf(PeerUpdate.parseFrom(pgb.build().toByteArray()))
            );
        }

        String runtime = "OpenJDK " + Runtime.version().version().stream()
            .map(String::valueOf)
            .reduce((a, b) -> a + "." + b)
            .orElse("21");
        String platform = detectPlatform();
        String arch = detectArch();
        String cpu = detectCpuModel(platform, arch);

        System.out.println("============================================================================");
        System.out.printf(
            Locale.ROOT,
            "OmniBuf-Java Benchmark Suite%s (%s / %s-%s / %s)%n",
            smokeMode ? " [SMOKE]" : "",
            runtime,
            platform,
            arch,
            cpu
        );
        System.out.println(
            "Workload: Canonical PeerUpdate (366B OmniBuf, 341B Protobuf, 313B Avro, 560B Cap'n Proto, 600B FlatBuffers)"
        );
        System.out.println("============================================================================");

        // 1. Full Message Encode Speed
        List<BenchmarkResultEntry> encodeResults = sortResults(List.of(
            runBenchmark(
                "OmniBuf (Generated)",
                omnibufBytes.length,
                true,
                true,
                smokeMode,
                () -> consumeBytes(PeerUpdateOmniBuf.marshal(genSample))
            ),
            runBenchmark(
                "OmniBuf (@OmniBufField)",
                annotatedBytes.length,
                true,
                false,
                smokeMode,
                () -> consumeBytes(OmniBufMapper.marshal(annotatedSample))
            ),
            runBenchmark(
                "OmniBuf (Protobuf)",
                omniProtoBytes.length,
                true,
                false,
                smokeMode,
                () -> consumeBytes(OmniBufProtobuf.marshal(protoSample))
            ),
            runBenchmark(
                "Protobuf (protobuf-java)",
                protoBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(protoSample.toByteArray())
            ),
            runBenchmark(
                "FlatBuffers",
                flatBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(encodeFlatBuffers(fbBuilder, flatSample))
            ),
            runBenchmark(
                "Avro (Raw Binary)",
                avroBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(avroCodec.encode(avroSample))
            ),
            runBenchmark(
                "Cap'n Proto",
                capnpBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(encodeCapnp(capnpBuilder, flatSample))
            ),
            runBenchmark(
                "MessagePack (Jackson)",
                msgpackBytes.length,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return consumeBytes(msgpackMapper.writeValueAsBytes(jacksonSample));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "JSON (Jackson)",
                jsonBytes.length,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return consumeBytes(jsonMapper.writeValueAsBytes(jacksonSample));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            )
        ));
        BenchmarkCategory encodeCat = new BenchmarkCategory(
            "encode",
            "Full Message Encode Speed",
            "ns",
            encodeResults
        );
        printCategoryTable(encodeCat);

        // 2. Full Message Decode Speed (all 11 fields read into lightweight digest; full checksum verified upfront)
        List<BenchmarkResultEntry> decodeResults = sortResults(List.of(
            runBenchmark(
                "OmniBuf (Generated)",
                null,
                true,
                true,
                smokeMode,
                () -> digestGenerated(PeerUpdateOmniBuf.unmarshal(omnibufBytes))
            ),
            runBenchmark(
                "OmniBuf (@OmniBufField)",
                null,
                true,
                false,
                smokeMode,
                () -> digestAnnotated(OmniBufMapper.unmarshal(annotatedBytes, AnnotatedPeerUpdate.class))
            ),
            runBenchmark(
                "OmniBuf (Protobuf)",
                null,
                true,
                false,
                smokeMode,
                () -> digestProtobuf(OmniBufProtobuf.unmarshal(omniProtoBytes, PeerUpdate.getDefaultInstance()))
            ),
            runBenchmark(
                "Protobuf (protobuf-java)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return digestProtobuf(PeerUpdate.parseFrom(protoBytes));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "FlatBuffers",
                null,
                false,
                false,
                smokeMode,
                () -> digestFlatBuffers(decodeFlatBuffers(flatBytes))
            ),
            runBenchmark(
                "Avro (Raw Binary)",
                null,
                false,
                false,
                smokeMode,
                () -> digestAvro(avroCodec.decode(avroBytes))
            ),
            runBenchmark(
                "Cap'n Proto",
                null,
                false,
                false,
                smokeMode,
                () -> digestFlatBuffers(decodeCapnp(capnpBytes))
            ),
            runBenchmark(
                "MessagePack (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return digestJackson(msgpackMapper.readValue(msgpackBytes, JacksonPeerUpdate.class));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "JSON (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return digestJackson(jsonMapper.readValue(jsonBytes, JacksonPeerUpdate.class));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            )
        ));
        BenchmarkCategory decodeCat = new BenchmarkCategory(
            "decode",
            "Full Message Decode Speed",
            "ns",
            decodeResults
        );
        printCategoryTable(decodeCat);

        // 3. Read a Single Nested Field
        List<BenchmarkResultEntry> lookupResults = sortResults(List.of(
            runBenchmark(
                "OmniBuf (Generated)",
                null,
                true,
                true,
                smokeMode,
                () -> {
                    OpaqueLocation loc = new OpaquePeerUpdate(omnibufBytes).getLocation();
                    String city = loc != null ? loc.getCity() : "";
                    if (!"Frankfurt".equals(city)) {
                        throw new IllegalStateException("Expected Frankfurt");
                    }
                    return city.charAt(0);
                }
            ),
            runBenchmark(
                "FlatBuffers",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    String city = lookupFlatBuffersCity(flatBytes);
                    if (!"Frankfurt".equals(city)) {
                        throw new IllegalStateException("Expected Frankfurt");
                    }
                    return city.charAt(0);
                }
            ),
            runBenchmark(
                "Cap'n Proto",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    String city = lookupCapnpCity(capnpBytes);
                    if (!"Frankfurt".equals(city)) {
                        throw new IllegalStateException("Expected Frankfurt");
                    }
                    return city.charAt(0);
                }
            ),
            runBenchmark(
                "Avro (Raw Binary)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    String city = avroCodec.lookupCity(avroBytes);
                    if (!"Frankfurt".equals(city)) {
                        throw new IllegalStateException("Expected Frankfurt");
                    }
                    return city.charAt(0);
                }
            ),
            runBenchmark(
                "Protobuf (protobuf-java)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        String city = PeerUpdate.parseFrom(protoBytes).getLocation().getCity();
                        if (!"Frankfurt".equals(city)) {
                            throw new IllegalStateException("Expected Frankfurt");
                        }
                        return city.charAt(0);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "MessagePack (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        String city = msgpackMapper
                            .readValue(msgpackBytes, JacksonPeerUpdate.class)
                            .location
                            .city;
                        if (!"Frankfurt".equals(city)) {
                            throw new IllegalStateException("Expected Frankfurt");
                        }
                        return city.charAt(0);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "JSON (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        String city = jsonMapper
                            .readValue(jsonBytes, JacksonPeerUpdate.class)
                            .location
                            .city;
                        if (!"Frankfurt".equals(city)) {
                            throw new IllegalStateException("Expected Frankfurt");
                        }
                        return city.charAt(0);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            )
        ));
        BenchmarkCategory lookupCat = new BenchmarkCategory(
            "lookup_city",
            "Read a Single Nested Field",
            "ns",
            lookupResults
        );
        printCategoryTable(lookupCat);

        // 4. Selective Single-Field Mutation
        List<BenchmarkResultEntry> mutateResults = sortResults(List.of(
            runBenchmark(
                "OmniBuf (Generated)",
                null,
                true,
                true,
                smokeMode,
                () -> {
                    OpaquePeerUpdate view = new OpaquePeerUpdate(omnibufBytes);
                    OpaqueLocation loc = view.getLocation();
                    if (loc != null && "Frankfurt".equals(loc.getCity())) {
                        view.setSequence(view.getSequence() + 1L);
                    }
                    return consumeBytes(view.marshal());
                }
            ),
            runBenchmark(
                "FlatBuffers",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    FlatPeerUpdate m = decodeFlatBuffers(flatBytes);
                    if (m.location != null && "Frankfurt".equals(m.location.city)) {
                        m.sequence = m.sequence + 1L;
                    }
                    return consumeBytes(encodeFlatBuffers(fbBuilder, m));
                }
            ),
            runBenchmark(
                "Avro (Raw Binary)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    AvroPeerUpdate m = avroCodec.decode(avroBytes);
                    if (m.location != null && "Frankfurt".equals(m.location.city)) {
                        m.sequence = m.sequence + 1L;
                    }
                    return consumeBytes(avroCodec.encode(m));
                }
            ),
            runBenchmark(
                "Cap'n Proto",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    FlatPeerUpdate m = decodeCapnp(capnpBytes);
                    if (m.location != null && "Frankfurt".equals(m.location.city)) {
                        m.sequence = m.sequence + 1L;
                    }
                    return consumeBytes(encodeCapnp(capnpBuilder, m));
                }
            ),
            runBenchmark(
                "Protobuf (protobuf-java)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        PeerUpdate parsed = PeerUpdate.parseFrom(protoBytes);
                        PeerUpdate.Builder b = parsed.toBuilder();
                        if ("Frankfurt".equals(parsed.getLocation().getCity())) {
                            b.setSequence(parsed.getSequence() + 1L);
                        }
                        return consumeBytes(b.build().toByteArray());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "MessagePack (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        JacksonPeerUpdate m =
                            msgpackMapper.readValue(msgpackBytes, JacksonPeerUpdate.class);
                        if (m.location != null && "Frankfurt".equals(m.location.city)) {
                            m.sequence = m.sequence + 1L;
                        }
                        return consumeBytes(msgpackMapper.writeValueAsBytes(m));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "JSON (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        JacksonPeerUpdate m = jsonMapper.readValue(jsonBytes, JacksonPeerUpdate.class);
                        if (m.location != null && "Frankfurt".equals(m.location.city)) {
                            m.sequence = m.sequence + 1L;
                        }
                        return consumeBytes(jsonMapper.writeValueAsBytes(m));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            )
        ));
        BenchmarkCategory mutateCat = new BenchmarkCategory(
            "mutate_sequence",
            "Selective Single-Field Mutation",
            "ns",
            mutateResults
        );
        printCategoryTable(mutateCat);

        // 5. Large Embedded Message Encode
        List<BenchmarkResultEntry> largeEncodeResults = sortResults(List.of(
            runBenchmark(
                "OmniBuf (Generated)",
                largeOmnibufBytes.length,
                true,
                true,
                smokeMode,
                () -> consumeBytes(PeerUpdateOmniBuf.marshal(largeGenSample))
            ),
            runBenchmark(
                "OmniBuf (@OmniBufField)",
                largeAnnotatedBytes.length,
                true,
                false,
                smokeMode,
                () -> consumeBytes(OmniBufMapper.marshal(largeAnnotatedSample))
            ),
            runBenchmark(
                "OmniBuf (Protobuf)",
                largeOmniProtoBytes.length,
                true,
                false,
                smokeMode,
                () -> consumeBytes(OmniBufProtobuf.marshal(largeProtoSample))
            ),
            runBenchmark(
                "Protobuf (protobuf-java)",
                largeProtoBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(largeProtoSample.toByteArray())
            ),
            runBenchmark(
                "FlatBuffers",
                largeFlatBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(encodeFlatBuffers(largeFbBuilder, largeFlatSample))
            ),
            runBenchmark(
                "Avro (Raw Binary)",
                largeAvroBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(largeAvroCodec.encode(largeAvroSample))
            ),
            runBenchmark(
                "Cap'n Proto",
                largeCapnpBytes.length,
                false,
                false,
                smokeMode,
                () -> consumeBytes(encodeCapnp(largeCapnpBuilder, largeFlatSample))
            ),
            runBenchmark(
                "MessagePack (Jackson)",
                largeMsgpackBytes.length,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return consumeBytes(msgpackMapper.writeValueAsBytes(largeJacksonSample));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "JSON (Jackson)",
                largeJsonBytes.length,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        return consumeBytes(jsonMapper.writeValueAsBytes(largeJacksonSample));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            )
        ));
        BenchmarkCategory largeEncodeCat = new BenchmarkCategory(
            "encode_nested_shift",
            "Large Embedded Message Encode",
            "ns",
            largeEncodeResults
        );
        printCategoryTable(largeEncodeCat);

        // 6. Embedded Message Growth
        List<BenchmarkResultEntry> growResults = sortResults(List.of(
            runBenchmark(
                "OmniBuf (Generated)",
                null,
                true,
                true,
                smokeMode,
                () -> {
                    OpaquePeerUpdate view = new OpaquePeerUpdate(manyOmnibufBytes);
                    OpaqueLocation loc = view.getLocation();
                    if (loc != null && "Frankfurt".equals(loc.getCity())) {
                        view.setLocation(
                            new OmniBufLocation()
                                .setRegion(loc.getRegion())
                                .setDatacenter(largeDc)
                                .setCity(loc.getCity())
                                .setRack(loc.getRack())
                                .setLatitude(loc.getLatitude())
                                .setLongitude(loc.getLongitude())
                        );
                    }
                    return consumeBytes(view.marshal());
                }
            ),
            runBenchmark(
                "FlatBuffers",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    FlatPeerUpdate m = decodeFlatBuffers(manyFlatBytes);
                    if (m.location != null && "Frankfurt".equals(m.location.city)) {
                        m.location.datacenter = largeDc;
                    }
                    return consumeBytes(encodeFlatBuffers(growFbBuilder, m));
                }
            ),
            runBenchmark(
                "Avro (Raw Binary)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    AvroPeerUpdate m = growAvroCodec.decode(manyAvroBytes);
                    if (m.location != null && "Frankfurt".equals(m.location.city)) {
                        m.location.datacenter = largeDc;
                    }
                    return consumeBytes(growAvroCodec.encode(m));
                }
            ),
            runBenchmark(
                "Cap'n Proto",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    FlatPeerUpdate m = decodeCapnp(manyCapnpBytes);
                    if (m.location != null && "Frankfurt".equals(m.location.city)) {
                        m.location.datacenter = largeDc;
                    }
                    return consumeBytes(encodeCapnp(growCapnpBuilder, m));
                }
            ),
            runBenchmark(
                "Protobuf (protobuf-java)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        PeerUpdate parsed = PeerUpdate.parseFrom(manyProtoBytes);
                        PeerUpdate.Builder b = parsed.toBuilder();
                        if ("Frankfurt".equals(parsed.getLocation().getCity())) {
                            b.setLocation(parsed.getLocation().toBuilder().setDatacenter(largeDc).build());
                        }
                        return consumeBytes(b.build().toByteArray());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "MessagePack (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        JacksonPeerUpdate m =
                            msgpackMapper.readValue(manyMsgpackBytes, JacksonPeerUpdate.class);
                        if (m.location != null && "Frankfurt".equals(m.location.city)) {
                            m.location.datacenter = largeDc;
                        }
                        return consumeBytes(msgpackMapper.writeValueAsBytes(m));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            ),
            runBenchmark(
                "JSON (Jackson)",
                null,
                false,
                false,
                smokeMode,
                () -> {
                    try {
                        JacksonPeerUpdate m =
                            jsonMapper.readValue(manyJsonBytes, JacksonPeerUpdate.class);
                        if (m.location != null && "Frankfurt".equals(m.location.city)) {
                            m.location.datacenter = largeDc;
                        }
                        return consumeBytes(jsonMapper.writeValueAsBytes(m));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            )
        ));
        BenchmarkCategory growCat = new BenchmarkCategory(
            "mutate_embedded_grow",
            "Embedded Message Growth",
            "ns",
            growResults
        );
        printCategoryTable(growCat);

        if (smokeMode) {
            System.out.println();
            System.out.println(
                "Smoke verification passed across all 6 categories (skipped writing testdata/benchmarks.json)."
            );
            return;
        }

        BenchmarkReport report = new BenchmarkReport(
            "java",
            runtime,
            platform,
            arch,
            cpu,
            "PeerUpdate",
            List.of(encodeCat, decodeCat, lookupCat, mutateCat, largeEncodeCat, growCat)
        );

        Path outPath = Path.of("testdata", "benchmarks.json");
        Files.createDirectories(outPath.getParent());
        ObjectMapper prettyJson = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        String jsonText = prettyJson.writeValueAsString(report) + "\n";
        Files.writeString(outPath, jsonText, StandardCharsets.UTF_8);

        System.out.println();
        System.out.println("Wrote structured benchmark results to " + outPath.toAbsolutePath());
    }
}
