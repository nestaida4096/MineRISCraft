package net.nestaida.mineriscraft.client.ui.engine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/** Deterministic hit testing, wrapped-text editing, dropdowns and clipboard dispatch. */
public final class UiInputDispatcher {
    private static final int SHIFT=1, CONTROL=2;
    private static final int BACKSPACE=259, DELETE=261, RIGHT=262, LEFT=263, DOWN=264, UP=265;
    private static final int HOME=268, END=269, ENTER=257, A=65, C=67, V=86, X=88;
    private UiNode focused;
    private boolean draggingText;
    private Consumer<String> textChangeListener = ignored -> { };
    private Supplier<String> clipboardRead = () -> "";
    private Consumer<String> clipboardWrite = ignored -> { };
    private ToIntFunction<String> textWidth = value -> value.length() * 6;
    private Map<UiNode,UiRect> layoutBounds = Map.of();

    public void setTextChangeListener(Consumer<String> listener) { textChangeListener = listener == null ? ignored -> { } : listener; }
    public void setClipboard(Supplier<String> read, Consumer<String> write) {
        clipboardRead = read == null ? () -> "" : read;
        clipboardWrite = write == null ? ignored -> { } : write;
    }
    public void setTextWidth(ToIntFunction<String> measure) { textWidth = measure == null ? value -> value.length() * 6 : measure; }
    public void setLayoutBounds(Map<UiNode,UiRect> bounds) { layoutBounds = bounds == null ? Map.of() : bounds; }

    public boolean mouseClicked(Map<UiNode,UiRect> bounds,double x,double y,int button) {
        if(button!=0)return false;
        UiNode hit=hitTest(bounds,x,y);
        UiNode keepDropdown = hit != null && hit.kind() == UiNode.Kind.SELECT ? hit
                : hit != null && hit.kind() == UiNode.Kind.LIST_ITEM && hit.parent() != null
                && hit.parent().kind() == UiNode.Kind.SELECT ? hit.parent() : null;
        closeDropdowns(bounds, keepDropdown);
        if(hit==null){draggingText=false;focused=null;return false;}
        if(!hit.enabled())return true;
        if(hit.kind()==UiNode.Kind.TEXT_FIELD){
            focused=hit;draggingText=true;moveCaretFromMouse(hit,bounds.get(hit),x,y,false);
        } else {
            draggingText=false;focused=null;
            if(hit.kind()==UiNode.Kind.CHECKBOX){hit.checked(!hit.checked());hit.click();}
            else if(hit.kind()==UiNode.Kind.BUTTON)hit.click();
            else if(hit.kind()==UiNode.Kind.SELECT)hit.toggleDropdown();
            else if(hit.kind()==UiNode.Kind.LIST_ITEM&&hit.parent()!=null){
                UiNode parent=hit.parent();parent.selectedIndex(parent.children().indexOf(hit));
                if(parent.kind()==UiNode.Kind.SELECT)parent.dropdownOpen(false);
                hit.click();parent.click();
            } else if(hit.kind()==UiNode.Kind.TAB&&hit.parent()!=null){
                UiNode tabs=hit.parent();tabs.selectedIndex(tabs.children().indexOf(hit));hit.click();tabs.click();
            }
        }
        return true;
    }

    private void moveCaretFromMouse(UiNode node,UiRect rect,double x,double y,boolean extend){
        if(rect==null)return;
        int px=Math.max(0,(int)(x-rect.x()-5));
        if(!node.multiline()){
            String text=node.text();int start=node.horizontalScroll();
            int index=UiTextLayout.indexAtX(text,new UiTextLayout.Line(start,text.length(),false),px,textWidth);
            node.moveCursor(index,extend);updateHorizontalScroll(rect);return;
        }
        List<UiTextLayout.Line> lines=visualLines(node,rect);
        int row=Math.max(0,Math.min(lines.size()-1,(int)((y-rect.y()-3)/10)+node.verticalScroll()));
        node.moveCursor(UiTextLayout.indexAtX(node.text(),lines.get(row),px,textWidth),extend);
        node.preferredVisualColumn(px);
        updateVerticalScroll(node,rect,lines);
    }

    public boolean keyPressed(int keyCode,int scanCode,int modifiers){
        if(focused==null||focused.kind()!=UiNode.Kind.TEXT_FIELD||!focused.enabled())return false;
        boolean shift=(modifiers&SHIFT)!=0,ctrl=(modifiers&CONTROL)!=0;
        String value=focused.text();int cursor=focused.cursor();
        if(ctrl&&keyCode==A){focused.selection(0,value.length());return true;}
        if(ctrl&&(keyCode==C||keyCode==X)){
            if(focused.hasSelection()){
                clipboardWrite.accept(value.substring(focused.selectionStart(),focused.selectionEnd()));
                if(keyCode==X){focused.replaceSelection("");notifyTextChanged();updateCaretViewport(null);}
            }return true;
        }
        if(ctrl&&keyCode==V){
            String pasted=clipboardRead.get();
            if(pasted!=null&&!pasted.isEmpty()){
                if(focused.multiline())pasted=pasted.replace("\r\n","\n").replace('\r','\n');
                else pasted=pasted.replace("\r\n"," ").replace('\n',' ').replace('\r',' ');
                focused.replaceSelection(pasted);focused.preferredVisualColumn(-1);notifyTextChanged();updateCaretViewport(null);
            }return true;
        }
        if(keyCode==BACKSPACE||keyCode==DELETE){
            if(focused.hasSelection())focused.replaceSelection("");
            else if(keyCode==BACKSPACE&&cursor>0){int prev=ctrl?previousWord(value,cursor):value.offsetByCodePoints(cursor,-1);focused.selection(prev,cursor).replaceSelection("");}
            else if(keyCode==DELETE&&cursor<value.length()){int next=ctrl?nextWord(value,cursor):value.offsetByCodePoints(cursor,1);focused.selection(cursor,next).replaceSelection("");}
            else return true;
            focused.preferredVisualColumn(-1);notifyTextChanged();updateCaretViewport(null);return true;
        }
        if(keyCode==LEFT||keyCode==RIGHT||keyCode==HOME||keyCode==END){
            int target;
            if(focused.multiline()){
                UiTextLayout.Line line=currentLine(focused,null);
                if(keyCode==HOME)target=line.start();
                else if(keyCode==END)target=line.end();
                else if(keyCode==LEFT)target=focused.hasSelection()&&!shift?focused.selectionStart():ctrl?previousWord(value,cursor):cursor==0?0:value.offsetByCodePoints(cursor,-1);
                else target=focused.hasSelection()&&!shift?focused.selectionEnd():ctrl?nextWord(value,cursor):cursor==value.length()?cursor:value.offsetByCodePoints(cursor,1);
            }else if(keyCode==HOME)target=0;
            else if(keyCode==END)target=value.length();
            else if(keyCode==LEFT)target=focused.hasSelection()&&!shift?focused.selectionStart():ctrl?previousWord(value,cursor):cursor==0?0:value.offsetByCodePoints(cursor,-1);
            else target=focused.hasSelection()&&!shift?focused.selectionEnd():ctrl?nextWord(value,cursor):cursor==value.length()?cursor:value.offsetByCodePoints(cursor,1);
            focused.moveCursor(target,shift);focused.preferredVisualColumn(-1);updateCaretViewport(null);return true;
        }
        if(keyCode==UP||keyCode==DOWN){
            if(!focused.multiline())return true;
            List<UiTextLayout.Line> lines=visualLines(focused,null);
            int row=UiTextLayout.visualLineForIndex(lines,cursor);
            UiTextLayout.Line current=lines.get(row);
            int desired=focused.preferredVisualColumn()<0?textWidth.applyAsInt(value.substring(current.start(),cursor)):focused.preferredVisualColumn();
            int next=Math.max(0,Math.min(lines.size()-1,row+(keyCode==UP?-1:1)));
            focused.moveCursor(UiTextLayout.indexAtX(value,lines.get(next),desired,textWidth),shift);
            focused.preferredVisualColumn(desired);updateCaretViewport(null);return true;
        }
        if(keyCode==ENTER){if(focused.multiline()){focused.replaceSelection("\n");focused.preferredVisualColumn(-1);notifyTextChanged();updateCaretViewport(null);}return true;}
        return false;
    }

    public boolean charTyped(char chr,int modifiers){
        if(focused==null||focused.kind()!=UiNode.Kind.TEXT_FIELD||!focused.enabled()||Character.isISOControl(chr))return false;
        focused.replaceSelection(String.valueOf(chr));focused.preferredVisualColumn(-1);notifyTextChanged();updateCaretViewport(null);return true;
    }
    public boolean mouseDragged(Map<UiNode,UiRect> bounds,double x,double y,int button){
        if(!draggingText||button!=0||focused==null)return false;
        moveCaretFromMouse(focused,bounds.get(focused),x,y,true);return true;
    }
    public boolean mouseReleased(int button){if(button!=0||!draggingText)return false;draggingText=false;return true;}

    public boolean mouseScrolled(Map<UiNode,UiRect> bounds,double x,double y,double amount){
        UiNode selected=null;long smallest=Long.MAX_VALUE;
        for(Map.Entry<UiNode,UiRect> e:bounds.entrySet()){
            UiNode n=e.getKey();UiRect r=e.getValue();
            if(n.kind()==UiNode.Kind.SCROLL&&r.contains(x,y)&&insideScrollAncestors(n,x,y,bounds)){
                long area=(long)r.width()*r.height();if(area<smallest){selected=n;smallest=area;}
            }
        }
        if(selected==null)return false;
        UiRect r=bounds.get(selected);
        selected.scrollOffset(Math.max(0,Math.min(selected.scrollContentHeight()-r.height(),selected.scrollOffset()-(int)Math.signum(amount)*18)));
        return true;
    }
    public UiNode focused(){return focused;}
    public void focusNext(Map<UiNode,UiRect> bounds,boolean backwards){
        List<UiNode> fields=new ArrayList<>();
        for(UiNode n:bounds.keySet())if(n.kind()==UiNode.Kind.TEXT_FIELD&&n.enabled()&&n.visible())fields.add(n);
        fields.sort(Comparator.comparingInt((UiNode n)->bounds.get(n).y()).thenComparingInt(n->bounds.get(n).x()));
        if(fields.isEmpty()){focused=null;return;}
        int i=fields.indexOf(focused);focused=fields.get(i<0?(backwards?fields.size()-1:0):Math.floorMod(i+(backwards?-1:1),fields.size()));
        focused.preferredVisualColumn(-1);
    }

    private List<UiTextLayout.Line> visualLines(UiNode node,UiRect rect){
        if(rect==null)rect=layoutBounds.get(node);
        int width=rect==null?120:Math.max(1,rect.width()-12);
        return UiTextLayout.wrap(node.text(),width,textWidth);
    }
    private UiTextLayout.Line currentLine(UiNode node,UiRect rect){
        List<UiTextLayout.Line> lines=visualLines(node,rect);
        return lines.get(UiTextLayout.visualLineForIndex(lines,node.cursor()));
    }
    private void updateCaretViewport(UiRect rect){
        if(focused==null)return;
        if(rect==null)rect=layoutBounds.get(focused);
        if(!focused.multiline()){if(rect!=null)updateHorizontalScroll(rect);return;}
        List<UiTextLayout.Line> lines=visualLines(focused,rect);
        int row=UiTextLayout.visualLineForIndex(lines,focused.cursor());
        int visible=Math.max(1,rect==null?5:(rect.height()-4)/10);
        int offset=focused.verticalScroll();
        if(row<offset)offset=row;else if(row>=offset+visible)offset=row-visible+1;
        focused.verticalScroll(offset);
    }
    private void updateVerticalScroll(UiNode node,UiRect rect,List<UiTextLayout.Line> lines){
        int row=UiTextLayout.visualLineForIndex(lines,node.cursor()),visible=Math.max(1,(rect.height()-4)/10);
        int offset=node.verticalScroll();if(row<offset)offset=row;else if(row>=offset+visible)offset=row-visible+1;
        node.verticalScroll(offset);
    }
    private void updateHorizontalScroll(UiRect rect){
        if(focused==null)return;
        int available=Math.max(1,rect.width()-12),start=Math.min(focused.horizontalScroll(),focused.cursor());
        String text=focused.text();
        while(start<focused.cursor()&&textWidth.applyAsInt(text.substring(start,focused.cursor()))>available)
            start=text.offsetByCodePoints(start,1);
        while(start>0){
            int previous=text.offsetByCodePoints(start,-1);
            if(textWidth.applyAsInt(text.substring(previous,focused.cursor()))>available)break;
            start=previous;
        }
        focused.horizontalScroll(start);
    }
    private void closeDropdowns(Map<UiNode,UiRect> bounds, UiNode keepOpen) {
        for (UiNode node : bounds.keySet()) {
            if (node.kind() == UiNode.Kind.SELECT && node != keepOpen) node.dropdownOpen(false);
        }
    }
    private void notifyTextChanged(){textChangeListener.accept(focused.text());}
    private UiNode hitTest(Map<UiNode,UiRect> bounds,double x,double y){
        UiNode selected=null;long smallest=Long.MAX_VALUE;
        for(Map.Entry<UiNode,UiRect> e:bounds.entrySet()){
            UiNode n=e.getKey();UiRect r=e.getValue();
            if(!n.visible()||!n.enabled()||!insideScrollAncestors(n,x,y,bounds))continue;
            if((n.kind()==UiNode.Kind.BUTTON||n.kind()==UiNode.Kind.TEXT_FIELD||n.kind()==UiNode.Kind.CHECKBOX
                    ||n.kind()==UiNode.Kind.SELECT||n.kind()==UiNode.Kind.LIST_ITEM||n.kind()==UiNode.Kind.TAB)
                    &&r.contains(x,y)){
                long area=(long)r.width()*r.height();if(area<smallest){selected=n;smallest=area;}
            }
        }return selected;
    }
    private boolean insideScrollAncestors(UiNode n,double x,double y,Map<UiNode,UiRect> bounds){
        for(UiNode p=n.parent();p!=null;p=p.parent())if(p.kind()==UiNode.Kind.SCROLL){
            UiRect r=bounds.get(p);if(r==null||!r.contains(x,y))return false;
        }return true;
    }
    private static int previousWord(String s,int i){while(i>0&&Character.isWhitespace(s.charAt(i-1)))i--;while(i>0&&!Character.isWhitespace(s.charAt(i-1)))i--;return i;}
    private static int nextWord(String s,int i){while(i<s.length()&&!Character.isWhitespace(s.charAt(i)))i++;while(i<s.length()&&Character.isWhitespace(s.charAt(i)))i++;return i;}
}