#if DEBUG
import Foundation
import RyadomCore

// Образцы для снимков экранов в проверке. В сборку для людей не попадают.
extension ChatSummary {
    public init(sample id: String, peer: String?, preview: String, date: Date, unread: Int = 0, isFavourite: Bool = false, group: String? = nil, size: Int? = nil, sender: String? = nil) {
        self.init(id: id, rooms: [id], title: group ?? "", peerID: peer, preview: preview, date: date, unread: unread, isFavourite: isFavourite, groupSize: size, previewSender: sender)
    }
}

extension ChatMessage {
    public init(sample id: String, from sender: String, isOwn: Bool, _ text: String, date: Date, quote: Quote? = nil, reactions: [Reaction] = [], attachment: Attachment? = nil, contact: ContactCard? = nil, gif: GifLink? = nil, isEdited: Bool = false, status: Status = .read) {
        self.init(id: id, eventID: "$" + id, sender: sender, isOwn: isOwn, text: text, date: date, isEdited: isEdited, isContent: true,
                  quote: quote, reactions: reactions, attachment: attachment, contact: contact, gif: gif, event: nil, progress: nil, status: status)
    }
}

extension ChatMessage {
    public init(sample id: String, from sender: String, _ event: GroupEvent, date: Date) {
        self.init(id: id, eventID: nil, sender: sender, isOwn: false, text: "", date: date, isEdited: false, isContent: false,
                  quote: nil, reactions: [], attachment: nil, contact: nil, gif: nil, event: event, progress: nil, status: .sent)
    }
}

extension Attachment {
    public init(sample kind: Kind, _ name: String, size: Int64, width: Int? = nil, height: Int? = nil, duration: TimeInterval? = nil, caption: String? = nil, waveform: [Float] = []) {
        self.kind = kind
        self.name = name
        mimeType = ""
        self.size = size
        self.width = width
        self.height = height
        self.duration = duration
        self.caption = caption
        self.waveform = waveform
        source = ""
        thumbnail = nil
        id = name
    }
}

extension ChatMessage.Quote { public init(sampleFrom sender: String, _ text: String, of eventID: String? = nil) { self.init(sender: sender, text: text, eventID: eventID) } }
extension ChatMessage.Reaction { public init(sample emoji: String, count: Int = 1, isMine: Bool = false) { self.init(emoji: emoji, count: count, isMine: isMine) } }
#endif
