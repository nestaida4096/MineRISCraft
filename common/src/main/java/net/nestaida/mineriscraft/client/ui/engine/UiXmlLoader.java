package net.nestaida.mineriscraft.client.ui.engine;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;
import java.io.IOException;
import java.io.InputStream;

/** Secure XML-to-component-tree loader using the MGSA UI definition format. */
public final class UiXmlLoader {
    private UiXmlLoader() {}
    public static UiNode load(Minecraft client,ResourceLocation id){
        if(client==null||id==null)throw new IllegalArgumentException("Minecraft and resource id are required");
        try(InputStream input=client.getResourceManager().open(id)){return load(input);}
        catch(IOException e){throw new IllegalArgumentException("Could not open UI resource: "+id,e);}
    }
    public static UiNode load(InputStream input){
        if(input==null)throw new IllegalArgumentException("UI XML input is missing");
        try{
            DocumentBuilderFactory f=DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            f.setFeature("http://xml.org/sax/features/external-general-entities",false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
            f.setXIncludeAware(false);f.setExpandEntityReferences(false);
            var builder=f.newDocumentBuilder();builder.setErrorHandler(new DefaultHandler(){
                @Override public void fatalError(SAXParseException e)throws SAXException{throw e;}
                @Override public void error(SAXParseException e)throws SAXException{throw e;}});
            Document d=builder.parse(input);Element root=d.getDocumentElement();
            if(!"ui".equals(root.getTagName()))throw new IllegalArgumentException("Root element must be <ui>");
            Element component=firstChild(root);if(component==null)throw new IllegalArgumentException("UI document has no root component");
            return parseNode(component);
        }catch(Exception e){throw new IllegalArgumentException("Could not parse UI definition",e);}
    }
    private static UiNode parseNode(Element e){
        UiNode.Kind kind;try{kind=UiNode.Kind.valueOf(e.getTagName().replace('-','_').toUpperCase());}
        catch(IllegalArgumentException ex){throw new IllegalArgumentException("Unsupported UI component: "+e.getTagName());}
        UiNode n=new UiNode(kind,e.getAttribute("id"),e.getAttribute("text"));
        sizing(n,e,"width");sizing(n,e,"height");
        n.minSize(integer(e,"min-width",0),integer(e,"min-height",0));
        n.maxSize(integer(e,"max-width",Integer.MAX_VALUE),integer(e,"max-height",Integer.MAX_VALUE));
        n.weight(decimal(e,"weight",1));n.gap(integer(e,"gap",0));n.padding(integer(e,"padding",0));
        String align=e.getAttribute("align");if(!align.isBlank())n.alignment(UiLayoutEngine.Alignment.valueOf(align.toUpperCase()));
        n.placeholder(e.getAttribute("placeholder"));n.tooltip(e.getAttribute("tooltip"));n.maxLength(integer(e,"max-length",Integer.MAX_VALUE));
        n.enabled(bool(e,"enabled",true));n.visible(bool(e,"visible",true));n.checked(bool(e,"checked",false));n.multiline(bool(e,"multiline",false));
        NodeList children=e.getChildNodes();for(int i=0;i<children.getLength();i++)if(children.item(i) instanceof Element child)n.add(parseNode(child));
        n.selectedIndex(integer(e,"selected-index",-1));return n;
    }
    private static void sizing(UiNode n,Element e,String axis){
        String v=e.getAttribute(axis);if(v.isBlank())v="content";
        UiNode.Sizing s=switch(v){case "content"->UiNode.Sizing.CONTENT;case "fill"->UiNode.Sizing.FILL;case "fixed"->UiNode.Sizing.FIXED;default->throw new IllegalArgumentException("Invalid "+axis+" sizing: "+v);};
        int amount=integer(e,axis+"-value",0);if(axis.equals("width"))n.width(s,amount);else n.height(s,amount);
    }
    private static int integer(Element e,String name,int fallback){String v=e.getAttribute(name);return v.isBlank()?fallback:Integer.parseInt(v);}
    private static boolean bool(Element e,String name,boolean fallback){String v=e.getAttribute(name);if(v.isBlank())return fallback;if(v.equalsIgnoreCase("true"))return true;if(v.equalsIgnoreCase("false"))return false;throw new IllegalArgumentException("Invalid boolean "+name);}
    private static float decimal(Element e,String name,float fallback){String v=e.getAttribute(name);if(v.isBlank())return fallback;float f=Float.parseFloat(v);if(!Float.isFinite(f))throw new IllegalArgumentException("Invalid decimal "+name);return f;}
    private static Element firstChild(Element p){NodeList c=p.getChildNodes();for(int i=0;i<c.getLength();i++)if(c.item(i) instanceof Element e)return e;return null;}
}