package net.nestaida.mineriscraft.client.ui.engine;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Shared Screen host: layout, rendering, hit testing and text input are engine-owned. */
public abstract class UiEngineScreen extends Screen {
    private final UiLayoutEngine layoutEngine=new UiLayoutEngine();
    private final UiRenderer renderer=new UiRenderer();
    private final UiInputDispatcher input=new UiInputDispatcher();
    private final Map<String,Consumer<String>> textBindings=new HashMap<>();
    private final ResourceLocation definition;
    private UiNode root;private Map<UiNode,UiRect> bounds=Map.of();

    protected UiEngineScreen(Component title,ResourceLocation definition){super(title);this.definition=definition;}
    protected UiEngineScreen(Component title){super(title);this.definition=null;}
    protected UiNode createUi(){if(definition==null)throw new IllegalStateException("Override createUi or provide XML resource");return UiXmlLoader.load(Minecraft.getInstance(),definition);}
    protected void onUiReady(){}
    protected UiTheme uiTheme(){return UiTheme.DEFAULT;}
    protected final UiNode root(){return root;}
    protected final UiInputDispatcher input(){return input;}
    protected final UiRect boundsOf(UiNode node){return bounds.get(node);}
    protected final UiNode component(String id){return root==null?null:root.findById(id);}
    protected final void bindClick(String id,Runnable action){
        UiNode n=require(id);if(n.kind()!=UiNode.Kind.BUTTON&&n.kind()!=UiNode.Kind.CHECKBOX&&n.kind()!=UiNode.Kind.SELECT&&n.kind()!=UiNode.Kind.TAB&&n.kind()!=UiNode.Kind.LIST_ITEM)throw new IllegalArgumentException("Component is not clickable: "+id);n.onClick(action);
    }
    protected final void bindTextChange(String id,Consumer<String> action){UiNode n=require(id);if(n.kind()!=UiNode.Kind.TEXT_FIELD)throw new IllegalArgumentException("Not a text field: "+id);textBindings.put(id,action==null?v->{}:action);}
    private UiNode require(String id){UiNode n=component(id);if(n==null)throw new IllegalArgumentException("Unknown component id: "+id);return n;}
    @Override protected void init(){
        root=createUi();root.indexById();renderer.setTheme(uiTheme());
        input.setClipboard(()->Minecraft.getInstance().keyboardHandler.getClipboard(),v->Minecraft.getInstance().keyboardHandler.setClipboard(v));
        input.setTextWidth(font::width);
        input.setTextChangeListener(v->{UiNode n=input.focused();if(n!=null){Consumer<String> c=textBindings.get(n.id());if(c!=null)c.accept(v);}});
        onUiReady();relayout();
    }
    protected final void relayout(){if(root!=null)bounds=layoutEngine.layout(root,new UiRect(0,0,width,height));input.setLayoutBounds(bounds);}
    @Override public void resize(Minecraft minecraft,int width,int height){super.resize(minecraft,width,height);relayout();}
    @Override public void render(GuiGraphics graphics,int mouseX,int mouseY,float partialTick){
        renderBackground(graphics,mouseX,mouseY,partialTick);relayout();renderer.render(graphics,font,root,bounds,mouseX,mouseY,input.focused());
        UiNode hovered=null;long area=Long.MAX_VALUE;
        for(var e:bounds.entrySet()){UiNode n=e.getKey();UiRect r=e.getValue();if(!n.visible()||n.tooltip().isEmpty()||!r.contains(mouseX,mouseY)||!insideScroll(n,mouseX,mouseY))continue;
            long a=(long)r.width()*r.height();if(a<area){area=a;hovered=n;}}
        if(hovered!=null)graphics.renderTooltip(font,Component.literal(hovered.tooltip()),mouseX,mouseY);
    }
    private boolean insideScroll(UiNode n,double x,double y){for(UiNode p=n.parent();p!=null;p=p.parent())if(p.kind()==UiNode.Kind.SCROLL){UiRect r=bounds.get(p);if(r==null||!r.contains(x,y))return false;}return true;}
    @Override public boolean mouseClicked(double x,double y,int button){return input.mouseClicked(bounds,x,y,button)||super.mouseClicked(x,y,button);}
    @Override public boolean keyPressed(int keyCode,int scanCode,int modifiers){if(keyCode==258){input.focusNext(bounds,(modifiers&1)!=0);return true;}return input.keyPressed(keyCode,scanCode,modifiers)||super.keyPressed(keyCode,scanCode,modifiers);}
    @Override public boolean keyReleased(int keyCode,int scanCode,int modifiers){return super.keyReleased(keyCode,scanCode,modifiers);}
    @Override public boolean charTyped(char chr,int modifiers){return input.charTyped(chr,modifiers)||super.charTyped(chr,modifiers);}
    @Override public boolean mouseDragged(double x,double y,int button,double dx,double dy){return input.mouseDragged(bounds,x,y,button)||super.mouseDragged(x,y,button,dx,dy);}
    @Override public boolean mouseReleased(double x,double y,int button){return input.mouseReleased(button)||super.mouseReleased(x,y,button);}
    @Override public boolean mouseScrolled(double x,double y,double scrollX,double scrollY){return input.mouseScrolled(bounds,x,y,scrollY)||super.mouseScrolled(x,y,scrollX,scrollY);}
    @Override public boolean isPauseScreen(){return false;}
}