// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef ENGINE_EXTENSION_APK_SCRIPT_FRAME_TREE_H_
#define ENGINE_EXTENSION_APK_SCRIPT_FRAME_TREE_H_

#include <map>
#include <set>
#include <string>

namespace chromorph {

// One full RFH observation, in parent-before-child order. Document IDs are
// canonicalized by ExtensionApiFrameIdMap before entering the tree.
class ScriptFrameTree {
 public:
  struct Node {
    int parent;
    int process;
    std::string document;
    std::string parent_document;
    std::string url;
    std::string origin;
    bool operator==(const Node&) const = default;
  };

  ScriptFrameTree(int process, const std::string& root) {
    nodes_.emplace(0, Node{-1, process, root, {}, {}, {}});
    documents_.insert(root);
  }

  bool Add(int id, int parent, int process, const std::string& document,
           const std::string& url, const std::string& origin) {
    auto ancestor = nodes_.find(parent);
    if (nodes_.size() >= 32 || id <= 0 || nodes_.contains(id) ||
        ancestor == nodes_.end() || process <= 0 || document.empty() ||
        !documents_.insert(document).second) {
      return false;
    }
    nodes_.emplace(id, Node{parent, process, document, ancestor->second.document,
                            url, origin});
    return true;
  }

  const std::map<int, Node>& nodes() const { return nodes_; }

  bool Retains(int id, const Node& node) const {
    auto current = nodes_.find(id);
    return current != nodes_.end() && current->second == node;
  }

  static bool Matches(int frame, const std::string& document, int target_frame,
                      const std::string& target_document) {
    return (target_frame == -1 || target_frame == frame) &&
           (target_document.empty() || target_document == document);
  }

 private:
  std::map<int, Node> nodes_;
  std::set<std::string> documents_;
};
}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_SCRIPT_FRAME_TREE_H_
