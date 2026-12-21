import com.blebulb.app.mesh.MiotMeshControl;

public final class WidgetPowerSelfTest {
    private static int checks;

    private static void bytes(String name, byte[] got, int... expected) {
        if (got == null || got.length != expected.length) {
            throw new AssertionError(name + " length mismatch");
        }
        for (int i = 0; i < expected.length; i++) {
            if ((got[i] & 0xff) != expected[i]) {
                throw new AssertionError(name + " byte " + i + " mismatch");
            }
        }
        checks++;
    }

    private static void state(String name, byte[] input, String expectedName, int expectedValue) {
        MiotMeshControl.YglcState state = MiotMeshControl.parseYglcNotify(input);
        if (state == null || !expectedName.equals(state.name) || state.value != expectedValue) {
            throw new AssertionError(name + " parse mismatch");
        }
        checks++;
    }

    public static void main(String[] args) {
        MiotMeshControl control = new MiotMeshControl(new byte[64]);
        bytes("set on", control.buildYglcSetOn(true), 0xaa, 0x03, 0x06, 0x01, 0x00);
        bytes("set off", control.buildYglcSetOn(false), 0xaa, 0x03, 0x06, 0x00, 0x00);
        bytes("get on", control.buildYglcGetOn(), 0xbb, 0x03, 0x06);
        state("notify on", new byte[]{0x03, 0x06, 0x01}, "on", 1);
        state("notify off", new byte[]{0x03, 0x06, 0x00}, "on", 0);
        if (MiotMeshControl.parseYglcNotify(new byte[]{0x03, 0x02, 0x0a}) != null) {
            throw new AssertionError("truncated color-temperature notify accepted");
        }
        checks++;
        System.out.println("PASS=" + checks + " FAIL=0");
    }
}
