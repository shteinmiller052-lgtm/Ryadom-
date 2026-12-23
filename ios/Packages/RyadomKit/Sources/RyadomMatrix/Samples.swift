#if DEBUG
import Foundation

// Образцы для снимков экранов в проверке. В сборку для людей не попадают.
extension ChatSummary {
    public init(sample id: String, peer: String, preview: String, date: Date, unread: Int = 0, isFavourite: Bool = false) {
        self.init(id: id, rooms: [id], title: "", peerID: peer, preview: preview, date: date, unread: unread, isFavourite: isFavourite)
    }
}

extension ChatMessage {
    public init(sample id: String, from sender: String, isOwn: Bool, _ text: String, date: Date, quote: Quote? = nil, reactions: [Reaction] = [], attachment: Attachment? = nil, isEdited: Bool = false, status: Status = .read) {
        self.init(id: id, eventID: "$" + id, sender: sender, isOwn: isOwn, text: text, date: date, isEdited: isEdited, isContent: true,
                  quote: quote, reactions: reactions, attachment: attachment, progress: nil, status: status)
    }
}

extension Attachment {
    public init(sample kind: Kind, _ name: String, size: Int64, width: Int? = nil, height: Int? = nil, duration: TimeInterval? = nil, caption: String? = nil) {
        self.kind = kind
        self.name = name
        mimeType = ""
        self.size = size
        self.width = width
        self.height = height
        self.duration = duration
        self.caption = caption
        source = ""
        thumbnail = nil
        id = name
    }
}

extension ChatMessage.Quote { public init(sampleFrom sender: String, _ text: String) { self.init(sender: sender, text: text) } }
extension ChatMessage.Reaction { public init(sample emoji: String, count: Int = 1, isMine: Bool = false) { self.init(emoji: emoji, count: count, isMine: isMine) } }
#endif
