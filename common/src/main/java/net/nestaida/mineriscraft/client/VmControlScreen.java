package net.nestaida.mineriscraft.client;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.nestaida.mineriscraft.client.ui.engine.UiEngineScreen;
import net.nestaida.mineriscraft.client.ui.engine.UiNode;
import net.nestaida.mineriscraft.client.ui.engine.UiXmlLoader;
import net.nestaida.mineriscraft.network.VmControlPackets;
import java.util.UUID;

/** VM manager built entirely from the shared declarative UI engine. */
public final class VmControlScreen extends UiEngineScreen {
    private String ramValue="512",vcpuValue="1",profileValue="default",isoValue="",guestIdValue="",status="Select a VM to inspect its details.";
    private UUID selectedVm;
    private String lastRenderedList="";

    public VmControlScreen(){super(Component.literal("MineRISCraft VM Manager"),
            ResourceLocation.fromNamespaceAndPath("mineriscraft","ui/vm_manager.xml"));}

    @Override protected void onUiReady(){
        bindTextChange("ram",v->ramValue=v);
        bindTextChange("vcpus",v->vcpuValue=v);
        bindTextChange("profile",v->profileValue=v);
        bindTextChange("iso",v->isoValue=v);
        bindTextChange("guest-id",v->guestIdValue=v);
        bindClick("create",this::createVm);
        bindClick("stop",this::deleteVm);
        bindClick("refresh",()->{VmControlPackets.requestList();setStatus("VM list refresh requested.");});
        bindClick("attach",this::attachIso);
        bindClick("eject",this::detachIso);
        bindClick("console",this::openConsole);
        bindClick("select",this::selectVm);
        VmControlPackets.requestList();
        refreshDynamicText();
    }
    private void createVm(){
        try{int ram=Integer.parseInt(ramValue.trim());int vcpus=Integer.parseInt(vcpuValue.trim());VmControlPackets.requestCreate(ram,vcpus,profileValue.trim(),isoValue.trim());setStatus("VM creation request sent.");}
        catch(NumberFormatException e){setStatus("RAM and vCPU count must be valid integers.");}
    }
    private UUID selectedOrEnteredVm(){
        String value=guestIdValue.trim();
        if(!value.isEmpty())return UUID.fromString(value);
        return selectedVm;
    }
    private void selectVm(){
        try{UUID id=UUID.fromString(guestIdValue.trim());selectedVm=id;setStatus("Selected VM "+id);refreshDynamicText();}
        catch(IllegalArgumentException e){setStatus("Enter a valid guest UUID to select a VM.");}
    }
    private void attachIso(){
        try{UUID id=selectedOrEnteredVm();if(id==null){setStatus("Select or enter a VM UUID first.");return;}
            VmControlPackets.requestAttachIso(id,isoValue.trim());setStatus("ISO attach request sent.");}
        catch(IllegalArgumentException e){setStatus("Enter a valid guest UUID.");}
    }
    private void detachIso(){
        UUID id=selectedVm;if(id==null){try{id=UUID.fromString(guestIdValue.trim());}catch(IllegalArgumentException ignored){}}
        if(id==null){setStatus("Select or enter a VM UUID first.");return;}
        VmControlPackets.requestDetachIso(id);setStatus("ISO eject request sent.");
    }
    private void deleteVm(){
        try{UUID id=selectedOrEnteredVm();if(id==null){setStatus("Select or enter a VM UUID first.");return;}
            VmControlPackets.requestClose(id);setStatus("VM stop and removal request sent.");}
        catch(IllegalArgumentException e){setStatus("Enter a valid guest UUID.");}
    }
    private void openConsole(){
        if(selectedVm==null){try{selectedVm=UUID.fromString(guestIdValue.trim());}catch(IllegalArgumentException ignored){}}
        if(selectedVm==null){setStatus("Select a VM first.");return;}
        minecraft.setScreen(new VmConsoleScreen(selectedVm,this));
    }
    private void setStatus(String value){status=value;UiNode n=component("status");if(n!=null)n.setText(VmControlPackets.lastStatusOr(status));}
    private void refreshDynamicText(){
        String list=VmControlPackets.lastVmList();
        UiNode listNode=component("vm-list");
        if(listNode!=null){
            String display=(list==null||list.isBlank())?"Waiting for server VM list...":formatVmList(list);
            if(!display.equals(lastRenderedList)){listNode.setText(display);lastRenderedList=display;}
        }
        UiNode details=component("details");
        if(details!=null){
            String[] fields=findEntry(list,selectedVm);
            details.setText(fields==null?(selectedVm==null?"No VM selected.":"Selected VM is no longer available.")
                    :"UUID: "+fields[0]+" | State: "+fields[2]+" | RAM: "+fields[1]+" MiB | Uptime: "+formatUptime(fields[5])
                    +" | Firmware: "+fields[6]+" | Disk: "+fields[7]+" | Network: "+fields[8]
                    +(fields.length>16?" | vCPUs: "+fields[16]:""));
        }
        UiNode statusNode=component("status");if(statusNode!=null)statusNode.setText(VmControlPackets.lastStatusOr(status));
    }
    private static String formatVmList(String list){
        StringBuilder out=new StringBuilder();
        for(String line:list.split("\\n")){String[] f=line.split("\\|",-1);if(f.length>=9){
            if(out.length()>0)out.append('\n');
            out.append(f[2]).append("  ").append(f[1]).append(" MiB  ").append(f[0])
                    .append("\nPC ").append(f[3]).append("  insn ").append(f[4])
                    .append("  uptime ").append(formatUptime(f[5]));
        }else{if(out.length()>0)out.append('\n');out.append(line);}}
        return out.length()==0?"No virtual machines registered.":out.toString();
    }
    private static String[] findEntry(String list,UUID id){
        if(list==null||id==null)return null;
        for(String line:list.split("\\n")){String[] f=line.split("\\|",-1);if(f.length>=9&&id.toString().equals(f[0]))return f;}
        return null;
    }
    private static String formatUptime(String value){
        try{long s=Long.parseLong(value);return(s/3600)+"h "+((s%3600)/60)+"m "+(s%60)+"s";}
        catch(NumberFormatException e){return "unknown";}
    }
    @Override public void render(net.minecraft.client.gui.GuiGraphics graphics,int mouseX,int mouseY,float partialTick){
        refreshDynamicText();super.render(graphics,mouseX,mouseY,partialTick);
    }
    @Override public boolean isPauseScreen(){return false;}
}