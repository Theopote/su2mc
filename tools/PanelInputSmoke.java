import com.su2mc.client.PanelInputState;

public final class PanelInputSmoke {
    static void check(boolean value,String detail) { if(!value) throw new AssertionError(detail); }
    public static void main(String[] args) {
        PanelInputState state=new PanelInputState();
        check(!state.key(10,false),"outside keyboard goes to game");
        check(state.move(true),"entering UI clears held game inputs");
        check(state.key(10,false),"held movement remains suppressed inside UI");
        state.move(false);
        check(state.key(10,false),"repeat after crossing stays suppressed until release");
        state.key(10,true);
        check(!state.key(10,false),"new outside press returns to game");
        state.move(true);
        check(state.button(1,true),"UI press captured");
        state.move(false);
        check(state.draggingUi(1),"slider keeps ownership outside panel");
        check(state.button(1,false),"release outside returns to UI");
        check(!state.worldButton(1),"UI release never becomes world attack");
        check(!state.button(3,true),"outside click goes to game");
        check(state.worldButton(3),"world hold tracked");
        state.move(true);
        check(!state.worldButton(3),"entering panel releases world use");
        state.button(3,false);
        state.suppressKey(41); state.reset();
        check(state.suppressed(41),"escape repeat consumed after closing");
        state.key(41,true); check(!state.suppressed(41),"escape release resets latch");
        check(!state.capturesMouse(),"no stale mouse captures after close");
        System.out.println("Input ownership and release checks passed");
    }
}
