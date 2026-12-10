package net.nestaida.mineriscraft.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.nestaida.mineriscraft.client.ui.engine.UiEngineScreen;
import net.nestaida.mineriscraft.client.ui.engine.UiNode;
import net.nestaida.mineriscraft.network.VmControlPackets;
import java.util.UUID;

/** UART console rendered and laid out by the shared UI engine. */
public final class VmConsoleScreen extends UiEngineScreen {
    private final UUID guestId;
    private final net.minecraft.client.gui.screens.Screen parent;
    private String inputValue="";
    private boolean keyboardCapture;

    public VmConsoleScreen(UUID guestId,net.minecraft.client.gui.screens.Screen parent){
        super(Component.literal("VM Console"),ResourceLocation.fromNamespaceAndPath("mineriscraft","ui/vm_console.xml"));
        this.guestId=guestId;this.parent=parent;
    }
    @Override protected void onUiReady(){
        bindTextChange("uart-input",v->inputValue=v);
        bindClick("send",this::sendInput);
        bindClick("keyboard-capture",()->{keyboardCapture=!keyboardCapture;component("keyboard-capture").setText(keyboardCapture?"Keyboard: On":"Keyboard: Off");});
        bindClick("display",()->minecraft.setScreen(new VmFirmwareScreen(guestId,this)));
        bindClick("back",()->minecraft.setScreen(parent));
    }
    private void sendInput(){
        if(!inputValue.isBlank()){VmControlPackets.requestConsoleInput(guestId,inputValue);inputValue="";component("uart-input").setText("");}
    }
    @Override public void render(GuiGraphics graphics,int mouseX,int mouseY,float partialTick){
        UiNode output=component("uart-output");
        if(output!=null)output.setText(VmConsoleBuffer.get(guestId));
        super.render(graphics,mouseX,mouseY,partialTick);
    }
    @Override public boolean keyPressed(int keyCode,int scanCode,int modifiers){
        UiNode field=component("uart-input");
        if(field!=null&&input().focused()==field)return super.keyPressed(keyCode,scanCode,modifiers);
        int evdev=toEvdevKey(keyCode);
        if(keyboardCapture&&evdev>=0){VmControlPackets.requestKeyboardInput(guestId,evdev,true);return true;}
        return super.keyPressed(keyCode,scanCode,modifiers);
    }
    @Override public boolean keyReleased(int keyCode,int scanCode,int modifiers){
        UiNode field=component("uart-input");
        if(field!=null&&input().focused()==field)return super.keyReleased(keyCode,scanCode,modifiers);
        int evdev=toEvdevKey(keyCode);
        if(keyboardCapture&&evdev>=0){VmControlPackets.requestKeyboardInput(guestId,evdev,false);return true;}
        return super.keyReleased(keyCode,scanCode,modifiers);
    }
    @Override public void onClose(){minecraft.setScreen(parent);}
    private static int toEvdevKey(int keyCode){
        if(keyCode>=65&&keyCode<=90){char key=(char)(keyCode+32);String[] rows={"qwertyuiop","asdfghjkl","zxcvbnm"};int[] bases={16,30,44};
            for(int i=0;i<rows.length;i++){int index=rows[i].indexOf(key);if(index>=0)return bases[i]+index;}}
        if(keyCode>=49&&keyCode<=57)return keyCode-47;if(keyCode==48)return 11;
        return switch(keyCode){case 32->57;case 257->28;case 258->15;case 259->14;case 260->110;case 261->111;
            case 262->106;case 263->105;case 264->108;case 265->103;case 266->104;case 267->109;
            case 268->102;case 269->107;case 340->42;case 341->29;case 342->56;case 344->54;case 345->97;case 346->100;default->-1;};
    }
}