package net.nestaida.mineriscraft.client.ui.engine;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import java.util.List;
import java.util.Map;

/** Minecraft 1.21.1 renderer; all geometry is supplied by UiLayoutEngine. */
public final class UiRenderer {
    private UiTheme theme;
    public UiRenderer(){this(UiTheme.DEFAULT);}
    public UiRenderer(UiTheme theme){setTheme(theme);}
    public void setTheme(UiTheme theme){this.theme=theme==null?UiTheme.DEFAULT:theme;}

    public void render(GuiGraphics g,Font font,UiNode root,Map<UiNode,UiRect> bounds,
                       double mouseX,double mouseY,UiNode focused){
        renderNode(g,font,root,bounds,mouseX,mouseY,focused,null);
        UiRect viewport=bounds.get(root);
        if(viewport!=null)g.enableScissor(viewport.x(),viewport.y(),viewport.right(),viewport.bottom());
        renderDropdownOverlays(g,font,root,bounds,mouseX,mouseY,focused,viewport);
        if(viewport!=null)g.disableScissor();
    }
    private void renderNode(GuiGraphics g,Font font,UiNode node,Map<UiNode,UiRect> bounds,
                            double mx,double my,UiNode focused,UiRect inheritedClip){
        UiRect r=bounds.get(node);if(r==null||!node.visible())return;
        if(r.width()>0&&r.height()>0)switch(node.kind()){
            case PANEL,SCROLL -> fill(g,r,theme.panelBackground());
            case BUTTON -> {fill(g,r,!node.enabled()?0xFF292D33:r.contains(mx,my)?theme.buttonHover():theme.buttonBackground());
                centered(g,font,node.text(),r,node.enabled()?theme.text():theme.disabledText());}
            case SELECT -> {fill(g,r,r.contains(mx,my)?theme.buttonHover():theme.buttonBackground());
                String selected=node.selectedIndex()>=0&&node.selectedIndex()<node.children().size()?node.children().get(node.selectedIndex()).text():node.text();
                g.drawString(font,selected,r.x()+6,r.y()+Math.max(0,(r.height()-9)/2),theme.text(),true);
                g.drawString(font,node.dropdownOpen()?"^":"v",r.right()-12,r.y()+Math.max(0,(r.height()-9)/2),theme.mutedText(),true);}
            case TABS -> { }
            case TAB -> {boolean active=node.parent()!=null&&node.parent().selectedIndex()==node.parent().children().indexOf(node);
                fill(g,r,active?theme.buttonHover():theme.buttonBackground());centered(g,font,node.text(),r,theme.text());
                if(active)g.fill(r.x(),r.bottom()-2,r.right(),r.bottom(),theme.accent());}
            case LIST_ITEM -> {boolean active=node.parent()!=null&&node.parent().selectedIndex()==node.parent().children().indexOf(node);
                fill(g,r,active?theme.buttonHover():r.contains(mx,my)?0xFF3F4854:theme.panelBackground());
                g.drawString(font,node.text(),r.x()+5,r.y()+Math.max(2,(r.height()-9)/2),theme.text(),true);}
            case CHECKBOX -> {int y=r.y()+(r.height()-12)/2;g.fill(r.x(),y,r.x()+12,y+12,theme.fieldBackground());
                g.fill(r.x(),y,r.x()+12,y+1,theme.fieldBorder());if(node.checked())g.fill(r.x()+3,y+3,r.x()+9,y+9,theme.accent());
                g.drawString(font,node.text(),r.x()+18,r.y()+Math.max(0,(r.height()-9)/2),node.enabled()?theme.text():theme.disabledText(),true);}
            case TEXT_FIELD -> renderTextField(g,font,node,r,focused==node,inheritedClip);
            case LABEL -> g.drawString(font,node.text(),r.x(),r.y()+Math.max(0,(r.height()-9)/2),theme.mutedText(),true);
            case SEPARATOR -> g.fill(r.x(),r.y(),r.right(),r.y()+Math.max(1,r.height()),theme.separator());
            default -> { }
        }
        boolean scroll=node.kind()==UiNode.Kind.SCROLL;UiRect childClip=inheritedClip;
        if(scroll){childClip=intersect(inheritedClip,r);g.enableScissor(childClip.x(),childClip.y(),childClip.right(),childClip.bottom());}
        if(node.kind()!=UiNode.Kind.SELECT)for(UiNode child:node.children())renderNode(g,font,child,bounds,mx,my,focused,childClip);
        if(scroll){g.disableScissor();if(inheritedClip!=null)g.enableScissor(inheritedClip.x(),inheritedClip.y(),inheritedClip.right(),inheritedClip.bottom());}
    }
    private void renderDropdownOverlays(GuiGraphics g,Font font,UiNode node,Map<UiNode,UiRect> bounds,double mx,double my,UiNode focused,UiRect inheritedClip){
        UiRect rect=bounds.get(node);if(rect==null||!node.visible())return;
        boolean scroll=node.kind()==UiNode.Kind.SCROLL;UiRect clip=scroll?intersect(inheritedClip,rect):inheritedClip;
        if(scroll)g.enableScissor(clip.x(),clip.y(),clip.right(),clip.bottom());
        if(node.kind()==UiNode.Kind.SELECT&&node.dropdownOpen()){for(UiNode option:node.children())if(bounds.containsKey(option))renderNode(g,font,option,bounds,mx,my,focused,clip);}
        else for(UiNode child:node.children())renderDropdownOverlays(g,font,child,bounds,mx,my,focused,clip);
        if(scroll){g.disableScissor();if(inheritedClip!=null)g.enableScissor(inheritedClip.x(),inheritedClip.y(),inheritedClip.right(),inheritedClip.bottom());}
    }
    private void renderTextField(GuiGraphics g,Font font,UiNode node,UiRect r,boolean focused,UiRect inheritedClip){
        g.fill(r.x(),r.y(),r.right(),r.bottom(),node.enabled()?theme.fieldBackground():0xFF292D33);
        g.fill(r.x(),r.y(),r.right(),r.y()+1,focused?theme.accent():theme.fieldBorder());
        UiRect textClip=intersect(inheritedClip,new UiRect(r.x()+3,r.y()+2,Math.max(0,r.width()-6),Math.max(0,r.height()-4)));
        g.enableScissor(textClip.x(),textClip.y(),textClip.right(),textClip.bottom());
        String value=node.text();
        if(value.isEmpty()){int y=r.y()+Math.max(2,(r.height()-9)/2);g.drawString(font,node.placeholder(),r.x()+5,y,0xFF858D98,true);
            if(focused)g.fill(r.x()+5,y-1,r.x()+6,y+9,theme.text());}
        else if(node.multiline())renderMultiline(g,font,node,r,focused);
        else {int start=Math.min(node.horizontalScroll(),node.cursor()),available=Math.max(1,r.width()-12);
            while(start<node.cursor()&&font.width(value.substring(start,node.cursor()))>available)start=value.offsetByCodePoints(start,1);
            while(start>0){int prev=value.offsetByCodePoints(start,-1);if(font.width(value.substring(prev,node.cursor()))>available)break;start=prev;}
            node.horizontalScroll(start);String visible=value.substring(start);int y=r.y()+Math.max(2,(r.height()-9)/2),x=r.x()+5;
            int a=Math.max(0,node.selectionStart()-start),b=Math.max(0,node.selectionEnd()-start);
            if(focused&&node.hasSelection()&&b>0){int sx=x+font.width(visible.substring(0,Math.min(a,visible.length()))),ex=x+font.width(visible.substring(0,Math.min(b,visible.length())));
                g.fill(sx,y-1,ex,y+10,0x885B91C9);}
            g.drawString(font,visible,x,y,theme.text(),true);
            if(focused){int c=Math.max(0,Math.min(visible.length(),node.cursor()-start));int cx=x+font.width(visible.substring(0,c));g.fill(cx,y-1,cx+1,y+10,theme.text());}}
        g.disableScissor();
        if(inheritedClip!=null)g.enableScissor(inheritedClip.x(),inheritedClip.y(),inheritedClip.right(),inheritedClip.bottom());
    }
    private void renderMultiline(GuiGraphics g,Font font,UiNode node,UiRect r,boolean focused){
        List<UiTextLayout.Line> lines=UiTextLayout.wrap(node.text(),Math.max(1,r.width()-12),font::width);
        int lineHeight=10,visible=Math.max(1,(r.height()-4)/lineHeight),cursorLine=UiTextLayout.visualLineForIndex(lines,node.cursor());
        int first=Math.max(0,Math.min(node.verticalScroll(),Math.max(0,lines.size()-visible)));
        if(cursorLine<first)first=cursorLine;else if(cursorLine>=first+visible)first=cursorLine-visible+1;node.verticalScroll(first);
        int y=r.y()+3;
        for(int i=first;i<Math.min(lines.size(),first+visible);i++){UiTextLayout.Line line=lines.get(i);String text=node.text().substring(line.start(),line.end());
            if(focused&&node.hasSelection()){int a=Math.max(line.start(),node.selectionStart()),b=Math.min(line.end(),node.selectionEnd());if(b>a){
                int sx=r.x()+5+font.width(node.text().substring(line.start(),a)),ex=r.x()+5+font.width(node.text().substring(line.start(),b));g.fill(sx,y-1,ex,y+10,0x885B91C9);}}
            g.drawString(font,text,r.x()+5,y,theme.text(),true);
            if(focused&&i==cursorLine){int offset=Math.max(0,Math.min(text.length(),node.cursor()-line.start()));int cx=r.x()+5+font.width(text.substring(0,offset));g.fill(cx,y-1,cx+1,y+10,theme.text());}y+=lineHeight;}
    }
    private UiRect intersect(UiRect a,UiRect b){if(a==null)return b;int x=Math.max(a.x(),b.x()),y=Math.max(a.y(),b.y()),right=Math.min(a.right(),b.right()),bottom=Math.min(a.bottom(),b.bottom());return new UiRect(x,y,Math.max(0,right-x),Math.max(0,bottom-y));}
    private void fill(GuiGraphics g,UiRect r,int color){g.fill(r.x(),r.y(),r.right(),r.bottom(),color);}
    private void centered(GuiGraphics g,Font f,String s,UiRect r,int color){int x=r.x()+Math.max(4,(r.width()-f.width(s))/2);g.drawString(f,s,x,r.y()+Math.max(0,(r.height()-9)/2),color,true);}
}