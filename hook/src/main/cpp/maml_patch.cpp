// Port of the Kotlin WidgetManifestPatch: the launcher never runs the module's Java side, so the
// battery widget manifest is patched here in native code from the zip bytes read in-process.

#include "maml_patch.h"

#include <string.h>
#include <string>

namespace port {
namespace {

constexpr char kColumns[] = "wearableBattery,wearableType,headsetBattery";
constexpr char kColumns2x1[] = "wearableBattery,wearableType,headsetBattery,gamingControllerBattery";

const char* kExtraColumns =
    "hp3_0t,hp3_0l,hp3_0c,hp3_1t,hp3_1l,hp3_1c,hp3_2t,hp3_2l,hp3_2c,"
    "hp2_0t,hp2_0l,hp2_0c,hp2_1t,hp2_1l,hp2_1c,"
    "hp1_0t,hp1_0l,hp1_0c";

const char* kDeclarations =
    "\n            <Variable name=\"hp3_0t\" type=\"int\" column=\"hp3_0t\" />"
    "\n            <Variable name=\"hp3_0l\" type=\"int\" column=\"hp3_0l\" />"
    "\n            <Variable name=\"hp3_0c\" type=\"int\" column=\"hp3_0c\" />"
    "\n            <Variable name=\"hp3_1t\" type=\"int\" column=\"hp3_1t\" />"
    "\n            <Variable name=\"hp3_1l\" type=\"int\" column=\"hp3_1l\" />"
    "\n            <Variable name=\"hp3_1c\" type=\"int\" column=\"hp3_1c\" />"
    "\n            <Variable name=\"hp3_2t\" type=\"int\" column=\"hp3_2t\" />"
    "\n            <Variable name=\"hp3_2l\" type=\"int\" column=\"hp3_2l\" />"
    "\n            <Variable name=\"hp3_2c\" type=\"int\" column=\"hp3_2c\" />"
    "\n            <Variable name=\"hp2_0t\" type=\"int\" column=\"hp2_0t\" />"
    "\n            <Variable name=\"hp2_0l\" type=\"int\" column=\"hp2_0l\" />"
    "\n            <Variable name=\"hp2_0c\" type=\"int\" column=\"hp2_0c\" />"
    "\n            <Variable name=\"hp2_1t\" type=\"int\" column=\"hp2_1t\" />"
    "\n            <Variable name=\"hp2_1l\" type=\"int\" column=\"hp2_1l\" />"
    "\n            <Variable name=\"hp2_1c\" type=\"int\" column=\"hp2_1c\" />"
    "\n            <Variable name=\"hp1_0t\" type=\"int\" column=\"hp1_0t\" />"
    "\n            <Variable name=\"hp1_0l\" type=\"int\" column=\"hp1_0l\" />"
    "\n            <Variable name=\"hp1_0c\" type=\"int\" column=\"hp1_0c\" />";

std::string typeExpr(int i) {
    switch (i) {
        case 0:
            return "ifelse(#hp_free==3,#hp3_0t,ifelse(#hp_free==2,#hp2_0t,#hp1_0t))";
        case 1:
            return "ifelse(#hp_free==3,#hp3_1t,ifelse(#hp_free==2,#hp2_1t,-1))";
        default:
            return "ifelse(#hp_free==3,#hp3_2t,-1)";
    }
}

std::string levelExpr(int i) {
    switch (i) {
        case 0:
            return "ifelse(#hp_free==3,#hp3_0l,ifelse(#hp_free==2,#hp2_0l,#hp1_0l))";
        case 1:
            return "ifelse(#hp_free==3,#hp3_1l,ifelse(#hp_free==2,#hp2_1l,0))";
        default:
            return "ifelse(#hp_free==3,#hp3_2l,0)";
    }
}

std::string chargingExpr(int i) {
    switch (i) {
        case 0:
            return "ifelse(#hp_free==3,#hp3_0c,ifelse(#hp_free==2,#hp2_0c,#hp1_0c))";
        case 1:
            return "ifelse(#hp_free==3,#hp3_1c,ifelse(#hp_free==2,#hp2_1c,0))";
        default:
            return "ifelse(#hp_free==3,#hp3_2c,0)";
    }
}

std::string freeExpr(int totalSlots, const std::string& gamepad, const std::string& wearable) {
    return std::to_string(totalSlots) + "-ifelse(#handleStatus,1,0)-ifelse(" + gamepad +
           "}0,1,0)-ifelse(!strIsEmpty(" + wearable + "),1,0)";
}

struct LoopArgs {
    const char* indent;
    std::string free;
    const char* level;
    const char* type;
    const char* charging;
    const char* index;
    const char* limit;
    bool talkback;
    bool preIncrement;
    const char* indexType;
};

std::string airPodsLoop(const LoopArgs& a) {
    std::string out;
    out += a.indent;
    out += "<VariableCommand name=\"hp_free\" type=\"int\" expression=\"" + a.free + "\" />\n";
    out += a.indent;
    out += "<LoopCommand count=\"3\" indexName=\"hp_i\" loopCondition=\"#";
    out += a.index;
    out += "{";
    out += a.limit;
    out += "\">\n";
    out += a.indent;
    out += "  <VariableCommand name=\"hp_t\" type=\"int\" expression=\"ifelse(#hp_i==0,";
    out += typeExpr(0);
    out += ",ifelse(#hp_i==1,";
    out += typeExpr(1);
    out += ",";
    out += typeExpr(2);
    out += "))\" />\n";
    out += a.indent;
    out += "  <VariableCommand name=\"hp_l\" type=\"int\" expression=\"ifelse(#hp_i==0,";
    out += levelExpr(0);
    out += ",ifelse(#hp_i==1,";
    out += levelExpr(1);
    out += ",";
    out += levelExpr(2);
    out += "))\" />\n";
    out += a.indent;
    out += "  <VariableCommand name=\"hp_c\" type=\"int\" expression=\"ifelse(#hp_i==0,";
    out += chargingExpr(0);
    out += ",ifelse(#hp_i==1,";
    out += chargingExpr(1);
    out += ",";
    out += chargingExpr(2);
    out += "))\" />\n";
    out += a.indent;
    out += "  <IfCommand ifCondition=\"#hp_t}0\">\n";
    out += a.indent;
    out += "    <Consequent>\n";
    if (a.preIncrement) {
        out += a.indent;
        out += "      <VariableCommand name=\"";
        out += a.index;
        out += "\" type=\"";
        out += a.indexType;
        out += "\" expression=\"#";
        out += a.index;
        out += "+1\" />\n";
    }
    out += a.indent;
    out += "      <VariableCommand name=\"";
    out += a.level;
    out += "\" type=\"number[]\" index=\"#";
    out += a.index;
    out += "\" expression=\"#hp_l\" />\n";
    out += a.indent;
    out += "      <VariableCommand name=\"";
    out += a.type;
    out += "\" type=\"number[]\" index=\"#";
    out += a.index;
    out += "\" expression=\"#hp_t\" />\n";
    out += a.indent;
    out += "      <VariableCommand name=\"";
    out += a.charging;
    out += "\" type=\"number[]\" index=\"#";
    out += a.index;
    out += "\" expression=\"#hp_c\" />\n";
    if (a.talkback) {
        out += a.indent;
        out += "      <VariableCommand name=\"talkback_battery_level_text\" type=\"string\" "
               "expression=\"@talkback_battery_level_text+ifelse(strIsEmpty(@talkback_battery_level_text),'', "
               "',')+strReplaceAll(@talkback_earphone_battery_level,'SLOT',#hp_l+'%')\" />\n";
        out += a.indent;
        out += "      <VariableCommand name=\"talkback_battery_level_text_not_cn\" type=\"string\" "
               "expression=\"@talkback_battery_level_text_not_cn+ifelse(strIsEmpty(@talkback_battery_level_text_not_cn),'', "
               "',')+#hp_l+'%'\" />\n";
    }
    if (!a.preIncrement) {
        out += a.indent;
        out += "      <VariableCommand name=\"";
        out += a.index;
        out += "\" type=\"";
        out += a.indexType;
        out += "\" expression=\"#";
        out += a.index;
        out += "+1\" />\n";
    }
    out += a.indent;
    out += "    </Consequent>\n";
    out += a.indent;
    out += "  </IfCommand>\n";
    out += a.indent;
    out += "</LoopCommand>\n";
    return out;
}

bool replaceFirst(std::string& text, const std::string& needle, const std::string& with) {
    size_t at = text.find(needle);
    if (at == std::string::npos) return false;
    text.replace(at, needle.size(), with);
    return true;
}

void replaceAll(std::string& text, const std::string& needle, const std::string& with) {
    if (needle.empty()) return;
    size_t at = 0;
    while ((at = text.find(needle, at)) != std::string::npos) {
        text.replace(at, needle.size(), with);
        at += with.size();
    }
}

bool patch2x2(const std::string& in, std::string* output) {
    if (in.find(kColumns) == std::string::npos) return false;
    if (in.find("#airpodDeviceLevel}0") == std::string::npos) return false;
    std::string out = in;
    replaceFirst(out, kColumns, std::string(kColumns) + "," + kExtraColumns);
    const std::string anchor =
        "<Variable name=\"gamepadDeviceLevel\" type=\"int\" column=\"gamingControllerBattery\" />";
    if (!replaceFirst(out, anchor, anchor + kDeclarations)) return false;
    const std::string open = "<IfCommand ifCondition=\"#airpodDeviceLevel}0\">";
    const size_t start = out.find(open);
    if (start == std::string::npos) return false;
    const size_t end = out.find("</IfCommand>", start);
    if (end == std::string::npos) return false;
    LoopArgs args{"        ", freeExpr(3, "#gamepadDeviceLevel", "@wearableDeviceLevel"),
                  "device_battery_level", "device_type", "device_charging", "device_arr_cur_index", "4",
                  true, false, "int"};
    std::string block = airPodsLoop(args);
    while (!block.empty() && block.back() == '\n') block.pop_back();
    block += "\n";
    out = out.substr(0, start) + block + out.substr(end + strlen("</IfCommand>"));
    replaceFirst(out, "<LoopCommand count=\"3\" loopCondition=\"#device_arr_cur_index{4\">",
                 "<LoopCommand count=\"4\" loopCondition=\"#device_arr_cur_index{4\">");
    replaceAll(out, "#device_type[#col]==3,",
               "(#device_type[#col]==3||#device_type[#col]}59),");
    const std::string typeDecl =
        "<Var name=\"device_type\" type=\"number[]\" size=\"4\" const=\"true\" values=\"-1,-1,-1,-1\" />";
    replaceFirst(out, typeDecl,
                 typeDecl +
                     "\n    <Var name=\"device_charging\" type=\"number[]\" size=\"4\" const=\"true\" "
                     "values=\"0,0,0,0\" />");
    for (int i = 0; i < 4; ++i) {
        std::string idx = std::to_string(i);
        replaceFirst(out,
                     "#is_phone_" + idx + "**#chargestate,'#29C84B',#device_battery_level[" + idx +
                         "]{20,'#F25B5B','#29C84B'",
                     "(#is_phone_" + idx + "**#chargestate)||(#device_type[" + idx +
                         "]}59**#device_charging[" + idx + "]),'#29C84B',#device_battery_level[" + idx +
                         "]{20,'#F25B5B','#29C84B'");
        std::string handleAnchor = "<Image name=\"handleIcon_" + idx + "\"";
        std::string hpCharge =
            "<Image name=\"hpChargeIcon_" + idx +
            "\" srcExp=\"'assets/device'+ifelse(#device_battery_level[" + idx +
            "]==100,'_charged','_charging')+@dark_suffix+'.webp'\" x=\"#device_size/2\" y=\"0\" "
            "w=\"#device_charge_icon_size\" h=\"#device_charge_icon_size\" "
            "pivotX=\"#device_charge_icon_size/2\" pivotY=\"#device_charge_icon_size/2\" "
            "align=\"center\" alignV=\"center\" visibility=\"#device_charging[" +
            idx + "]**#device_type[" + idx + "]}59\" />\n                ";
        replaceFirst(out, handleAnchor, hpCharge + handleAnchor);
    }
    *output = std::move(out);
    return true;
}

bool patch2x1(const std::string& in, std::string* output) {
    if (in.find(kColumns2x1) == std::string::npos) return false;
    std::string out = in;
    replaceFirst(out, kColumns2x1, std::string(kColumns2x1) + "," + kExtraColumns);
    const std::string anchor =
        "<Variable name=\"gamepadDeviceLevel_sest8q\" type=\"int\" column=\"gamingControllerBattery\" />";
    if (!replaceFirst(out, anchor, anchor + kDeclarations)) return false;
    const std::string comment = "<!-- 顺序：耳机、摄影手柄、蓝牙手柄、穿戴 -->";
    const size_t start = out.find(comment);
    if (start == std::string::npos) return false;
    const size_t end = out.find("<VariableCommand name=\"device_1_level\"", start);
    if (end == std::string::npos) return false;
    LoopArgs args{"    ", freeExpr(2, "#gamepadDeviceLevel_sest8q", "@wearableDeviceLevel_sest8q"),
                  "device_battery_level_sest8q", "device_type_sest8q", "device_charging_sest8q", "deviceCount", "3",
                  false, true, "number"};
    std::string loop = airPodsLoop(args);
    const std::string originalOpen =
        "<LoopCommand count=\"4\" indexName=\"col\" loopCondition=\"#deviceCount{3\">";
    const size_t originalStart = out.find(originalOpen, start);
    if (originalStart == std::string::npos || originalStart > end) return false;
    const size_t originalEnd = out.find("</LoopCommand>", originalStart);
    if (originalEnd == std::string::npos) return false;
    std::string block = out.substr(originalStart, originalEnd - originalStart);
    replaceAll(block, "(#col==0**#airpodDeviceLevel_sest8q}0)||", "");
    replaceAll(block, "#col==0,#airpodDeviceLevel_sest8q,", "");
    replaceAll(block, "ifelse(#col==0,3,#col==1,4,", "ifelse(#col==1,4,");
    out = out.substr(0, start) + loop + "    " + block + out.substr(originalEnd);
    replaceAll(out, "#device_type_sest8q[#col]==3,",
               "(#device_type_sest8q[#col]==3||#device_type_sest8q[#col]}59),");
    const std::string typeDecl2x1 =
        "<Var name=\"device_type_sest8q\" type=\"number[]\" size=\"4\" const=\"true\" values=\"-1,-1,-1,-1\" />";
    replaceFirst(out, typeDecl2x1,
                 typeDecl2x1 +
                     "\n    <Var name=\"device_charging_sest8q\" type=\"number[]\" size=\"4\" const=\"true\" "
                     "values=\"0,0,0,0\" />");
    const std::string iconSrcVar =
        "<Var name=\"device_icon_src\" type=\"string\" "
        "expression=\"ifelse(#__darkmode==0,'assets/device.webp','assets/device_dark.webp')\" />";
    replaceFirst(out, iconSrcVar,
                 iconSrcVar +
                     "\n    <Var name=\"device_icon_src_1\" type=\"string\" "
                     "expression=\"ifelse(#__darkmode==0,'assets/device.webp',ifelse(#device_srcid_1}59,"
                     "'assets/device_dark21.webp','assets/device_dark.webp'))\" />"
                     "\n    <Var name=\"device_icon_src_2\" type=\"string\" "
                     "expression=\"ifelse(#__darkmode==0,'assets/device.webp',ifelse(#device_srcid_2}59,"
                     "'assets/device_dark21.webp','assets/device_dark.webp'))\" />"
                     "\n    <Var name=\"device_icon_src_3\" type=\"string\" "
                     "expression=\"ifelse(#__darkmode==0,'assets/device.webp',ifelse(#device_srcid_3}59,"
                     "'assets/device_dark21.webp','assets/device_dark.webp'))\" />");
    for (int i = 1; i <= 3; ++i) {
        std::string idx = std::to_string(i);
        replaceFirst(out, "src=\"@device_icon_src\" srcid=\"#device_srcid_" + idx + "\"",
                     "src=\"@device_icon_src_" + idx + "\" srcid=\"#device_srcid_" + idx + "\"");
        replaceFirst(out,
                     "ifelse(#device_" + idx + "_level{20,'#F25B5B','#29C84B')",
                     "ifelse(#device_" + idx + "_type}59**#device_charging_sest8q[" + idx +
                         "],'#29C84B',ifelse(#device_" + idx + "_level{20,'#F25B5B','#29C84B'))");
        std::string handleAnchor = "<Image name=\"charge_icon_handle_" + idx + "\"";
        std::string hpCharge =
            "<Image name=\"hp_charge_icon_" + idx +
            "\" x=\"#arc_wh/2\" y=\"#arc_weight/2\" w=\"#charge_icon_wh\" h=\"#charge_icon_wh\" "
            "pivotX=\"#charge_icon_wh/2\" pivotY=\"#charge_icon_wh/2\" align=\"center\" alignV=\"center\" "
            "srcExp=\"'assets/normal_charge'+ifelse(#device_" + idx +
            "_level==100,'_full','')+@dark_suffix+'.webp'\" visibility=\"#device_" + idx +
            "_type}59**#device_charging_sest8q[" + idx + "]\" />\n        ";
        replaceFirst(out, handleAnchor, hpCharge + handleAnchor);
    }
    *output = std::move(out);
    return true;
}

}  // namespace

bool patch_manifest(const char* input, size_t size, std::string* output) {
    if (!input || size == 0 || !output) return false;
    std::string text(input, size);
    return text.find("device_arr_cur_index") != std::string::npos ? patch2x2(text, output)
                                                                 : patch2x1(text, output);
}

}  // namespace port
