package net.nestaida.mineriscraft.client;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.Minecraft;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads the client screen navigation from the packaged XML UI definition.
 * XML controls presentation metadata only; all VM operations remain in Java
 * and are validated by the logical server.
 */
final class VmUiDefinition {
    private static final ResourceLocation RESOURCE =
            ResourceLocation.fromNamespaceAndPath("mineriscraft", "ui/vm_manager.xml");

    private final String title;
    private final List<Tab> tabs;

    private VmUiDefinition(String title, List<Tab> tabs) {
        this.title = title;
        this.tabs = List.copyOf(tabs);
    }

    static VmUiDefinition load() {
        try (InputStream input = Minecraft.getInstance().getResourceManager()
                .getResource(RESOURCE).orElseThrow().open()) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);

            Document document = factory.newDocumentBuilder().parse(input);
            Element root = document.getDocumentElement();
            List<Tab> tabs = new ArrayList<>();
            NodeList nodes = root.getElementsByTagName("tab");
            for (int i = 0; i < nodes.getLength(); i++) {
                if (nodes.item(i) instanceof Element element) {
                    String id = element.getAttribute("id");
                    String label = element.getAttribute("label");
                    String status = element.getAttribute("status");
                    if (!id.isBlank() && !label.isBlank()) {
                        tabs.add(new Tab(id, label, !"planned".equalsIgnoreCase(status)));
                    }
                }
            }
            if (tabs.isEmpty()) {
                throw new IllegalStateException("VM manager XML has no navigation tabs.");
            }
            String title = root.getAttribute("title");
            return new VmUiDefinition(title.isBlank() ? "MineRISCraft VM Manager" : title, tabs);
        } catch (Exception exception) {
            throw new IllegalStateException("Could not load MineRISCraft VM manager XML.", exception);
        }
    }

    String title() {
        return title;
    }

    List<Tab> tabs() {
        return tabs;
    }

    record Tab(String id, String label, boolean implemented) {
    }
}
