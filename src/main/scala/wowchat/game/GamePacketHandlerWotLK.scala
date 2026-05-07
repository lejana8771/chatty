package wowchat.game

import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.concurrent.{ScheduledFuture, TimeUnit}

import wowchat.common._
import io.netty.buffer.{ByteBuf, PooledByteBufAllocator}

import scala.collection.mutable
import scala.util.Random

class GamePacketHandlerWotLK(realmId: Int, realmName: String, sessionKey: Array[Byte], gameEventCallback: CommonConnectionCallback)
  extends GamePacketHandlerTBC(realmId, realmName, sessionKey, gameEventCallback) with GamePacketsWotLK {

  private val SMSG_GROUP_LIST_WOTLK = 0x7d
  private val SMSG_PARTY_COMMAND_RESULT_WOTLK = 0x7f
  private val CMSG_GROUP_INVITE_WOTLK = 0x6e
  private val CMSG_GROUP_DISBAND_WOTLK = 0x7b
  private val CMSG_PARTY_SUGGEST_INVITE_WOTLK = 0x013d
  private var autoLeaveGroupFuture: Option[ScheduledFuture[_]] = None
  private var inGroup: Boolean = false
  private val pendingInviteWhisperGuids = mutable.Set.empty[Long]

  /** Addon information specific to WotLK expansion */
  override protected val addonInfo: Array[Byte] = Array(
    0x9E, 0x02, 0x00, 0x00, 0x78, 0x9C, 0x75, 0xD2, 0xC1, 0x6A, 0xC3, 0x30, 0x0C, 0xC6, 0x71, 0xEF,
    0x29, 0x76, 0xE9, 0x9B, 0xEC, 0xB4, 0xB4, 0x50, 0xC2, 0xEA, 0xCB, 0xE2, 0x9E, 0x8B, 0x62, 0x7F,
    0x4B, 0x44, 0x6C, 0x39, 0x38, 0x4E, 0xB7, 0xF6, 0x3D, 0xFA, 0xBE, 0x65, 0xB7, 0x0D, 0x94, 0xF3,
    0x4F, 0x48, 0xF0, 0x47, 0xAF, 0xC6, 0x98, 0x26, 0xF2, 0xFD, 0x4E, 0x25, 0x5C, 0xDE, 0xFD, 0xC8,
    0xB8, 0x22, 0x41, 0xEA, 0xB9, 0x35, 0x2F, 0xE9, 0x7B, 0x77, 0x32, 0xFF, 0xBC, 0x40, 0x48, 0x97,
    0xD5, 0x57, 0xCE, 0xA2, 0x5A, 0x43, 0xA5, 0x47, 0x59, 0xC6, 0x3C, 0x6F, 0x70, 0xAD, 0x11, 0x5F,
    0x8C, 0x18, 0x2C, 0x0B, 0x27, 0x9A, 0xB5, 0x21, 0x96, 0xC0, 0x32, 0xA8, 0x0B, 0xF6, 0x14, 0x21,
    0x81, 0x8A, 0x46, 0x39, 0xF5, 0x54, 0x4F, 0x79, 0xD8, 0x34, 0x87, 0x9F, 0xAA, 0xE0, 0x01, 0xFD,
    0x3A, 0xB8, 0x9C, 0xE3, 0xA2, 0xE0, 0xD1, 0xEE, 0x47, 0xD2, 0x0B, 0x1D, 0x6D, 0xB7, 0x96, 0x2B,
    0x6E, 0x3A, 0xC6, 0xDB, 0x3C, 0xEA, 0xB2, 0x72, 0x0C, 0x0D, 0xC9, 0xA4, 0x6A, 0x2B, 0xCB, 0x0C,
    0xAF, 0x1F, 0x6C, 0x2B, 0x52, 0x97, 0xFD, 0x84, 0xBA, 0x95, 0xC7, 0x92, 0x2F, 0x59, 0x95, 0x4F,
    0xE2, 0xA0, 0x82, 0xFB, 0x2D, 0xAA, 0xDF, 0x73, 0x9C, 0x60, 0x49, 0x68, 0x80, 0xD6, 0xDB, 0xE5,
    0x09, 0xFA, 0x13, 0xB8, 0x42, 0x01, 0xDD, 0xC4, 0x31, 0x6E, 0x31, 0x0B, 0xCA, 0x5F, 0x7B, 0x7B,
    0x1C, 0x3E, 0x9E, 0xE1, 0x93, 0xC8, 0x8D
  ).map(_.toByte)

  override protected def channelParse(msg: Packet): Unit = {
    msg.id match {
      case SMSG_NAME_QUERY if handle_PENDING_INVITE_NAME_QUERY(msg) => ()
      case SMSG_GROUP_INVITE => handle_SMSG_GROUP_INVITE(msg)
      case SMSG_GROUP_LIST_WOTLK => handle_SMSG_GROUP_LIST()
      case SMSG_PARTY_COMMAND_RESULT_WOTLK => handle_SMSG_PARTY_COMMAND_RESULT(msg)
      case _ => super.channelParse(msg)
    }
  }

  private def handle_SMSG_GROUP_LIST(): Unit = {
    inGroup = true
    logger.info("Received group list update after group invite handling")
    scheduleAutoLeaveGroup()
  }

  private def handle_PENDING_INVITE_NAME_QUERY(msg: Packet): Boolean = {
    val copy = Packet(msg.id, msg.byteBuf.copy)
    val nameQueryMessage = try {
      parseNameQuery(copy)
    } finally {
      copy.byteBuf.release
    }

    if (!pendingInviteWhisperGuids.remove(nameQueryMessage.guid)) {
      return false
    }

    playerRoster += nameQueryMessage.guid -> Player(nameQueryMessage.name, nameQueryMessage.charClass)
    sendGroupInvite(nameQueryMessage.name)
    true
  }

  private def handle_SMSG_GROUP_INVITE(msg: Packet): Unit = {
    val inviteStatus = if (msg.byteBuf.readableBytes > 0) msg.byteBuf.readByte else 0
    val inviterName = if (msg.byteBuf.readableBytes > 0) msg.readString else "unknown"

    if (Global.config.wow.autoAcceptGroupInvites && inviteStatus == 1) {
      sendGroupAccept(inviterName, 250, withPadding = false)
      sendGroupAccept(inviterName, 1250, withPadding = true)
    } else if (Global.config.wow.autoAcceptGroupInvites) {
      logger.info(s"Ignored group invite from $inviterName with status $inviteStatus")
    } else {
      logger.info(s"Group invite from $inviterName ignored because auto_accept_group_invites is disabled")
    }
  }

  private def sendGroupAccept(inviterName: String, delayMillis: Long, withPadding: Boolean): Unit = {
    executorService.schedule(
      new Runnable {
        override def run(): Unit = {
          ctx.foreach(ctx => {
            val packet =
              if (withPadding) {
                val out = PooledByteBufAllocator.DEFAULT.buffer(4, 4)
                out.writeIntLE(0)
                Packet(CMSG_GROUP_ACCEPT, out)
              } else {
                Packet(CMSG_GROUP_ACCEPT)
              }

            ctx.writeAndFlush(packet)
          })
          logger.info(s"Sent group invite accept for $inviterName after ${delayMillis}ms withPadding=$withPadding")
        }
      },
      delayMillis,
      TimeUnit.MILLISECONDS
    )
  }

  private def handle_SMSG_PARTY_COMMAND_RESULT(msg: Packet): Unit = {
    val operation = if (msg.byteBuf.readableBytes >= 4) msg.byteBuf.readIntLE else -1
    val name = if (msg.byteBuf.readableBytes > 0) msg.readString else ""
    val result = if (msg.byteBuf.readableBytes >= 4) msg.byteBuf.readIntLE else -1
    val value = if (msg.byteBuf.readableBytes >= 4) msg.byteBuf.readIntLE else -1
    logger.info(s"Received party command result: operation=$operation name=$name result=$result value=$value")
  }

  private def scheduleAutoLeaveGroup(): Unit = {
    val delayMinutes = Global.config.wow.autoLeaveGroupAfterMinutes
    if (delayMinutes <= 0) {
      return
    }

    if (autoLeaveGroupFuture.exists(future => !future.isDone && !future.isCancelled)) {
      return
    }

    autoLeaveGroupFuture.foreach(_.cancel(false))
    autoLeaveGroupFuture = Some(
      executorService.schedule(
        new Runnable {
          override def run(): Unit = {
            ctx.foreach(_.writeAndFlush(Packet(CMSG_GROUP_DISBAND_WOTLK)))
            autoLeaveGroupFuture = None
            inGroup = false
            logger.info(s"Left group automatically after $delayMinutes minute(s)")
          }
        },
        delayMinutes.toLong,
        TimeUnit.MINUTES
      )
    )
    logger.info(s"Scheduled automatic group leave in $delayMinutes minute(s)")
  }

  private def sendGroupInvite(playerName: String): Unit = {
    sendGroupInvitePacket(playerName, 0, "invite")
    sendPartySuggestInvite(playerName)
  }

  private def sendPartySuggestInvite(playerName: String): Unit = {
    ctx.foreach(ctx => {
      val out = PooledByteBufAllocator.DEFAULT.buffer(64, 64)
      out.writeBytes(playerName.getBytes("UTF-8"))
      out.writeByte(0)
      ctx.writeAndFlush(Packet(CMSG_PARTY_SUGGEST_INVITE_WOTLK, out))
      logger.info(s"Sent party suggest invite to $playerName from whisper command")
    })
  }

  private def sendGroupInvitePacket(playerName: String, unknown1: Int, mode: String): Unit = {
    ctx.foreach(ctx => {
      val out = PooledByteBufAllocator.DEFAULT.buffer(64, 64)
      out.writeBytes(playerName.getBytes("UTF-8"))
      out.writeByte(0)
      out.writeIntLE(unknown1)
      ctx.writeAndFlush(Packet(CMSG_GROUP_INVITE_WOTLK, out))
      logger.info(s"Sent group $mode to $playerName from whisper command")
    })
  }

  private def handleInviteWhisper(guid: Long, message: String): Boolean = {
    if (!message.trim.equalsIgnoreCase(getInviteWhisperCommand)) {
      return false
    }

    playerRoster.get(guid).fold({
      pendingInviteWhisperGuids += guid
      sendNameQuery(guid)
      logger.info(s"Received group invite whisper command from guid $guid; resolving name")
    })(player => sendGroupInvite(player.name))

    true
  }

  private def getInviteWhisperCommand: String = {
    val configuredValue = Global.config.wow.getClass.getMethods
      .find(_.getName == "inviteWhisperCommand")
      .map(_.invoke(Global.config.wow).asInstanceOf[String])

    if (configuredValue.exists(_.nonEmpty)) {
      return configuredValue.get
    }

    val property = "config.file"
    val config = Option(System.getProperty(property)).fold(com.typesafe.config.ConfigFactory.load())(file => {
      com.typesafe.config.ConfigFactory.parseFile(new java.io.File(file)).withFallback(com.typesafe.config.ConfigFactory.load()).resolve
    })

    if (config.hasPath("wow.invite_whisper_command")) {
      config.getString("wow.invite_whisper_command")
    } else {
      "inv"
    }
  }

  override protected def parseAuthChallenge(msg: Packet): AuthChallengeMessage = {
    val account = Global.config.wow.account

    msg.byteBuf.skipBytes(4) // wotlk
    val serverSeed = msg.byteBuf.readInt
    val clientSeed = Random.nextInt
    val out = PooledByteBufAllocator.DEFAULT.buffer(200, 400)
    out.writeShortLE(0)
    out.writeIntLE(WowChatConfig.getGameBuild)
    //out.writeIntLE(12344)
    out.writeIntLE(0)
    out.writeBytes(account)
    out.writeByte(0)
    out.writeInt(0) // wotlk
    out.writeInt(clientSeed)
    out.writeIntLE(0) // wotlk
    out.writeIntLE(0) // wotlk
    out.writeIntLE(realmId) // wotlk
    out.writeLongLE(3) // wotlk
    //out.writeLongLE(2)

    val md = MessageDigest.getInstance("SHA1")
    md.update(account)
    md.update(Array[Byte](0, 0, 0, 0))
    md.update(ByteUtils.intToBytes(clientSeed))
    md.update(ByteUtils.intToBytes(serverSeed))
    md.update(sessionKey)
    out.writeBytes(md.digest)

    out.writeBytes(addonInfo)

    AuthChallengeMessage(sessionKey, out)
  }

  override protected def parseNameQuery(msg: Packet): NameQueryMessage = {
    val guid = unpackGuid(msg.byteBuf)

    val nameKnown = msg.byteBuf.readByte // wotlk
    val (name, charClass) = if (nameKnown == 0) {
      val name = msg.readString
      msg.skipString // realm name for cross bg usage

      // wotlk changed the char info to bytes
      msg.byteBuf.skipBytes(1) // race
      msg.byteBuf.skipBytes(1) // gender
      val charClass = msg.byteBuf.readByte
      (name, charClass)
    } else {
      logger.error(s"RECV SMSG_NAME_QUERY - Name not known for guid $guid")
      ("UNKNOWN", 0xFF.toByte)
    }

    NameQueryMessage(guid, name, charClass)
  }

  override protected def parseCharEnum(msg: Packet): Option[CharEnumMessage] = {
    val characterBytes = Global.config.wow.character.toLowerCase.getBytes("UTF-8")
    val charactersNum = msg.byteBuf.readByte

    // Iterate through all characters in the enum message (we only care about GUID and name)
    (0 until charactersNum).foreach(i => {
      val guid = msg.byteBuf.readLongLE // Read character GUID
      val name = msg.readString // Read character name
      val race = msg.byteBuf.readByte // Read character race (used to determine language in chat)

      // Skip over irrelevant character details
      msg.byteBuf.skipBytes(1) // class
      msg.byteBuf.skipBytes(1) // gender
      msg.byteBuf.skipBytes(1) // skin
      msg.byteBuf.skipBytes(1) // face
      msg.byteBuf.skipBytes(1) // hair style
      msg.byteBuf.skipBytes(1) // hair color
      msg.byteBuf.skipBytes(1) // facial hair
      msg.byteBuf.skipBytes(1) // level
      msg.byteBuf.skipBytes(4) // zone
      msg.byteBuf.skipBytes(4) // map (could be useful for city-specific channels)

      msg.byteBuf.skipBytes(12) // x + y + z coordinates

      val guildGuid = msg.byteBuf.readIntLE // Read character's guild GUID
      if (name.toLowerCase.getBytes("UTF-8").sameElements(characterBytes)) {
        return Some(CharEnumMessage(name, guid, race, guildGuid)) // Return character enum message if names match
      }

      // Skip remaining character details
      msg.byteBuf.skipBytes(4) // character flags
      msg.byteBuf.skipBytes(4) // character customize flags (WotLK only)
      msg.byteBuf.skipBytes(1) // first login
      msg.byteBuf.skipBytes(12) // pet info
      msg.byteBuf.skipBytes(19 * 9) // equipment info (TBC has 9 slot equipment info)
      msg.byteBuf.skipBytes(4 * 9) // bag display (WotLK has all 4 bags)
    })
    None // Return None if no character matches
  }

  override protected def parseChatMessage(msg: Packet): Option[ChatMessage] = {
    val tp = msg.byteBuf.readByte // Read chat message type

    val lang = msg.byteBuf.readIntLE // Read language of the chat message
    // Ignore addon messages
    if (lang == -1) {
      return None
    }

    // Ignore messages from self unless it's a system message
    val guid = msg.byteBuf.readLongLE
    if (tp != ChatEvents.CHAT_MSG_SYSTEM && guid == selfCharacterId.get) {
      return None
    }

    msg.byteBuf.skipBytes(4) // Skip unnecessary bytes
    val gmMessage = msg.id == SMSG_GM_MESSAGECHAT // Check if the message is from a GM

    // Skip additional data for GM messages
    if (msg.id == SMSG_GM_MESSAGECHAT) {
      msg.byteBuf.skipBytes(4)
      msg.skipString
    }

    // Read channel name if the message type is channel-based
    val channelName = if (tp == ChatEvents.CHAT_MSG_CHANNEL) {
      Some(msg.readString)
    } else {
      None
    }

    val isInviteWhisper = tp == ChatEvents.CHAT_MSG_WHISPER

    // Ignore unhandled channels unless it's a guild achievement message or an invite whisper command
    if (tp != ChatEvents.CHAT_MSG_GUILD_ACHIEVEMENT && !Global.wowToDiscord.contains((tp, channelName.map(_.toLowerCase))) && !isInviteWhisper) {
      return None
    }

    msg.byteBuf.skipBytes(8) // Skip GUID again

    val txtLen = msg.byteBuf.readIntLE // Read the length of the chat text
    val txt = msg.byteBuf.readCharSequence(txtLen - 1, Charset.forName("UTF-8")).toString // Read the chat text
    msg.byteBuf.skipBytes(1) // Skip null terminator
    msg.byteBuf.skipBytes(1) // Skip chat tag

    if (isInviteWhisper) {
      if (handleInviteWhisper(guid, txt)) {
        return None
      }

      if (!Global.wowToDiscord.contains((tp, channelName.map(_.toLowerCase)))) {
        return None
      }
    }

    // Handle guild achievement events
    if (tp == ChatEvents.CHAT_MSG_GUILD_ACHIEVEMENT) {
      handleAchievementEvent(guid, msg.byteBuf.readIntLE)
      None
    } else {
      Some(ChatMessage(guid, tp, txt, channelName, gmMessage))
    }
  }

  protected def handleAchievementEvent(guid: Long, achievementId: Int): Unit = {
    // This is a guild event so GUID MUST be in roster already
    // (unless some weird edge case -> achievement came before roster update)
    guildRoster.get(guid).foreach(player => {
      Global.discord.sendAchievementNotification(player.name, achievementId)
    })
  }

  // Unpack GUID from ByteBuf
  // Saving those single 0 bytes like whoa
  private def unpackGuid(byteBuf: ByteBuf): Long = {
    val set = byteBuf.readByte

    (0 until 8).foldLeft(0L) {
      case (result, i) =>
        val onBit = 1 << i
        if ((set & onBit) == onBit) {
          result | ((byteBuf.readByte & 0xFFL) << (i * 8))
        } else {
          result
        }
    }
  }
}
